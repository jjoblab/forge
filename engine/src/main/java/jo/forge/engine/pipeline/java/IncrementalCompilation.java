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
final class IncrementalCompilation {

    /** La part des sources au-delà de laquelle le complet gagne (50 %). */
    static final double PART_COMPLETE = 0.5;

    /** Le plan d'une compilation : complet ou incrémental. */
    record Plan(boolean full, String reason, List<Path> toCompile,
                List<String> classesToDelete) {

        /** Rien à compiler du tout (les sources n'ont pas changé). */
        boolean rienAFaire() {
            return !full && toCompile.isEmpty() && classesToDelete.isEmpty();
        }
    }

    private final IncrementalState state;
    private final List<Path> sources;
    private final Path project;

    /**
     * @param etat    l'état du build précédent (peut être null : complet).
     * @param sources les sources Java ACTUELLES du module (avec générées),
     *                en chemins ABSOLUS.
     * @param projet  la racine du projet (clés de sources relatives).
     */
    IncrementalCompilation(IncrementalState state, List<Path> sources,
                            Path project) {
        this.state = state;
        this.sources = List.copyOf(sources);
        this.project = project;
    }

    /**
     * Le plan initial : les fichiers à recompiler et les classes à supprimer,
     * ou la compilation complète avec sa raison.
     */
    Plan planifier(Texts texts) throws IOException {
        if (state == null) {
            return new Plan(true, texts.incrementalReasonNoState(),
                    List.copyOf(sources), List.of());
        }
        List<Path> toCompile = new ArrayList<>();
        Set<String> classesToDelete = new LinkedHashSet<>();
        for (Path source : sources) {
            String key = key(source);
            IncrementalState.SourceState known = state.sources().get(key);
            if (known == null) {
                toCompile.add(source); // AJOUTÉE.
            } else if (!known.fingerprint()
                    .equals(IncrementalState.hash(Files.readAllBytes(source)))) {
                toCompile.add(source); // MODIFIÉE.
                classesToDelete.addAll(known.classes());
            }
        }
        Set<String> currentKeys = new HashSet<>();
        for (Path source : sources) {
            currentKeys.add(key(source));
        }
        for (Map.Entry<String, IncrementalState.SourceState> known
                : state.sources().entrySet()) {
            if (!currentKeys.contains(known.getKey())) {
                classesToDelete.addAll(known.getValue().classes());
            }
        }
        if (toCompile.isEmpty() && classesToDelete.isEmpty()) {
            return new Plan(false, null, List.of(), List.of());
        }
        if (toCompile.size() > sources.size() * PART_COMPLETE) {
            return new Plan(true, texts.incrementalReasonHalfModule(
                    toCompile.size(), sources.size()),
                    List.copyOf(sources), List.of());
        }
        return new Plan(false, null, toCompile,
                new ArrayList<>(classesToDelete));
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
    List<Path> close(Set<Path> recompilees,
                      Map<String, BytecodeAnalysis.Analysis> nouvelles,
                      Set<String> supprimees) {
        // 1. Les classes changeantes : les RECOMPILÉES dont l'ABI ou les
        //    CONSTANTES diffèrent de l'état, et les DISPARUES (celles des
        //    fichiers recompilés ou supprimés qui n'existent plus — PAS les
        //    classes intactes, qui n'ont simplement pas été relues).
        Set<String> changed = new HashSet<>(supprimees);
        for (Map.Entry<String, BytecodeAnalysis.Analysis> fresh
                : nouvelles.entrySet()) {
            String className = fresh.getKey();
            BytecodeAnalysis.Analysis old = state.analyses().get(className);
            if (old == null) {
                continue; // Classe NOUVELLE : un symbole de plus ne casse rien.
            }
            if (!fresh.getValue().abiFingerprint().equals(
                    old.abiFingerprint())) {
                changed.add(className); // ABI changée.
            }
        }
        if (changed.isEmpty()) {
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
        Set<String> changedConstants = new HashSet<>();
        for (Map.Entry<String, BytecodeAnalysis.Analysis> fresh
                : nouvelles.entrySet()) {
            String className = fresh.getKey();
            BytecodeAnalysis.Analysis old = state.analyses().get(className);
            if (old != null && !fresh.getValue().constantsFingerprint()
                    .equals(old.constantsFingerprint())) {
                changedConstants.add(nomSimple(className));
            }
        }
        for (String supprimee : supprimees) {
            if (state.analyses().containsKey(supprimee)) {
                changedConstants.add(nomSimple(supprimee));
            }
        }
        // 3. Les fichiers NON recompilés dont une classe référence une classe
        //    changeante (bytecode), ou dont le texte QUALIFIE une classe
        //    changeante de constantes (source).
        List<Path> toFollow = new ArrayList<>();
        for (Path source : sources) {
            if (recompilees.contains(source) || toFollow.contains(source)) {
                continue;
            }
            IncrementalState.SourceState known = state.sources().get(key(source));
            if (known == null) {
                continue; // Ajoutée : déjà dans une passe.
            }
            for (String qualifiee : known.qualified()) {
                if (changedConstants.contains(qualifiee)) {
                    toFollow.add(source);
                    break;
                }
            }
            if (!toFollow.isEmpty()
                    && toFollow.get(toFollow.size() - 1).equals(source)) {
                continue;
            }
            for (String className : known.classes()) {
                BytecodeAnalysis.Analysis analysis = state.analyses().get(className);
                if (analysis == null) {
                    continue;
                }
                for (String reference : analysis.typesReferences()) {
                    if (changed.contains(reference)) {
                        toFollow.add(source);
                        break;
                    }
                }
                if (!toFollow.isEmpty()
                        && toFollow.get(toFollow.size() - 1).equals(source)) {
                    break;
                }
            }
        }
        return toFollow;
    }

    /** Le nom simple du premier niveau (« demo/Sujet$1 » → « Sujet »). */
    private static String nomSimple(String internalName) {
        int slash = internalName.lastIndexOf('/');
        int dollar = internalName.indexOf('$', slash + 1);
        return dollar > 0 ? internalName.substring(slash + 1, dollar)
                : internalName.substring(slash + 1);
    }

    /**
     * Les classes du module QUALIFIÉES dans le texte d'une source
     * ({@code Constante.MAX}, {@code Sujet.cree()}) — les noms simples
     * majuscules suivis d'un point, retenus s'ils correspondent à une classe
     * du module. C'est la dépendance que le bytecode ne porte PAS quand la
     * valeur est une constante inlinée.
     */
    static List<String> qualifiedClasses(Path source,
                                          Set<String> moduleClasses)
            throws IOException {
        String text = Files.readString(source, StandardCharsets.UTF_8);
        Set<String> nomsSimples = new HashSet<>();
        for (String className : moduleClasses) {
            nomsSimples.add(nomSimple(className));
        }
        java.util.regex.Matcher scanner = QUALIFIEE.matcher(text);
        Set<String> found = new java.util.LinkedHashSet<>();
        while (scanner.find()) {
            String name = scanner.group(1);
            if (nomsSimples.contains(name)) {
                found.add(name);
            }
        }
        return new ArrayList<>(found);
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
    IncrementalState newState(String contextFingerprint, Set<Path> recompilees,
                               Map<String, List<String>> classes,
                               Map<String, BytecodeAnalysis.Analysis> analyses,
                               Path output)
            throws IOException {
        Map<String, IncrementalState.SourceState> sourceStates =
                new LinkedHashMap<>();
        Map<String, BytecodeAnalysis.Analysis> stateAnalyses =
                new LinkedHashMap<>();
        Set<String> moduleClasses = new HashSet<>();
        classes.values().forEach(moduleClasses::addAll);
        if (state != null) {
            moduleClasses.addAll(state.analyses().keySet());
        }
        for (Path source : sources) {
            String key = key(source);
            if (recompilees.contains(source)) {
                List<String> produites = classes.getOrDefault(
                        source.toAbsolutePath().normalize().toString(),
                        List.of());
                sourceStates.put(key, new IncrementalState.SourceState(
                        IncrementalState.hash(Files.readAllBytes(source)),
                        produites,
                        qualifiedClasses(source, moduleClasses)));
                for (String className : produites) {
                    BytecodeAnalysis.Analysis analysis = analyses.get(className);
                    if (analysis != null) {
                        stateAnalyses.put(className, analysis);
                    }
                }
            } else if (state != null) {
                IncrementalState.SourceState known = state.sources().get(key);
                if (known != null) {
                    sourceStates.put(key, known);
                    for (String className : known.classes()) {
                        BytecodeAnalysis.Analysis analysis = state.analyses()
                                .get(className);
                        if (analysis != null) {
                            stateAnalyses.put(className, analysis);
                        }
                    }
                }
            }
        }
        purgerOrphelines(sourceStates, output);
        return IncrementalState.fromTables(sourceStates, stateAnalyses, contextFingerprint);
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
            Map<String, IncrementalState.SourceState> sourceStates, Path output)
            throws IOException {
        java.util.Set<String> revendiquees = new HashSet<>();
        for (IncrementalState.SourceState sourceState : sourceStates.values()) {
            revendiquees.addAll(sourceState.classes());
        }
        if (!Files.isDirectory(output)) {
            return;
        }
        try (var walk = Files.walk(output)) {
            walk.filter(Files::isRegularFile)
                    .filter(f -> f.getFileName().toString().endsWith(".class"))
                    .forEach(f -> {
                        String internalName = output.relativize(f).toString()
                                .replace('\\', '/')
                                .replaceAll("\\.class$", "");
                        if (!revendiquees.contains(internalName)) {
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
    IncrementalState fullState(String contextFingerprint,
                                Map<String, List<String>> classes,
                                Map<String, BytecodeAnalysis.Analysis> analyses,
                                Path output) throws IOException {
        Map<String, IncrementalState.SourceState> sourceStates =
                new LinkedHashMap<>();
        Map<String, BytecodeAnalysis.Analysis> stateAnalyses =
                new LinkedHashMap<>();
        Set<String> moduleClasses = new HashSet<>();
        classes.values().forEach(moduleClasses::addAll);
        for (Path source : sources) {
            String key = key(source);
            List<String> produites = classes.getOrDefault(
                    source.toAbsolutePath().normalize().toString(), List.of());
            sourceStates.put(key, new IncrementalState.SourceState(
                    IncrementalState.hash(Files.readAllBytes(source)),
                    produites,
                    qualifiedClasses(source, moduleClasses)));
            for (String className : produites) {
                BytecodeAnalysis.Analysis analysis = analyses.get(className);
                if (analysis == null) {
                    // Une classe produite sans analyse lue : la relire du
                    // répertoire de sortie (le compilateur l'a écrite).
                    Path file = output.resolve(className + ".class");
                    if (Files.isRegularFile(file)) {
                        analysis = BytecodeAnalysis.read(file);
                    }
                }
                if (analysis != null) {
                    stateAnalyses.put(className, analysis);
                }
            }
        }
        return IncrementalState.fromTables(sourceStates, stateAnalyses, contextFingerprint);
    }

    /** Les analyses de bytecode des classes listées, lues du répertoire. */
    static Map<String, BytecodeAnalysis.Analysis> readAnalyses(
            List<String> classes, Path output) {
        Map<String, BytecodeAnalysis.Analysis> analyses = new LinkedHashMap<>();
        for (String className : classes) {
            Path file = output.resolve(className + ".class");
            if (!Files.isRegularFile(file)) {
                continue;
            }
            try {
                analyses.put(className, BytecodeAnalysis.read(file));
            } catch (IOException unreadable) {
                // Une classe illisible après compilation : l'état ne la
                // connaîtra pas — la fermeture la traitera comme changeante
                // (conservateur), le build reste juste.
            }
        }
        return analyses;
    }

    /** La clé relative unifiée d'une source. */
    private String key(Path source) {
        return IncrementalState.sourceKey(project,
                source.toAbsolutePath().normalize());
    }
}

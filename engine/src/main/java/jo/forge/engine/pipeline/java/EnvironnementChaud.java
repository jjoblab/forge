package jo.forge.engine.pipeline.java;

import org.eclipse.jdt.internal.compiler.env.INameEnvironment;
import org.eclipse.jdt.internal.compiler.env.NameEnvironmentAnswer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * L'environnement de noms du travailleur chaud (chantier 1) : la même
 * sémantique que l'environnement CLASSIQUE historique
 * ({@code HeadlessCompiler.EnvironmentNames} — répertoires d'abord, jars
 * ensuite, tranches lambda embarquées en dernier recours), mais les jars
 * passent par le {@link CacheBibliotheques} du processus.
 *
 * <p><b>Isolation</b> : un environnement est construit POUR UNE REQUÊTE —
 * ses répertoires (les classes des modules frères, qui changent à chaque
 * build) y sont lus à jour, ses listes viennent de la requête. Seuls les
 * jars immuables partagent leurs lecteurs d'une requête à l'autre : une
 * requête ne voit jamais l'état d'une autre.</p>
 */
final class EnvironnementChaud implements INameEnvironment {

    private final List<Path> repertoires;
    private final List<CacheBibliotheques.JarChaud> jars;
    private final Set<String> paquets;
    private final Map<String, byte[]> tranches;

    /**
     * Construit l'environnement d'une requête.
     *
     * @param repertoires les dépendances RÉPERTOIRES (classes des frères) —
     *                    jamais cachées, relues à chaque requête.
     * @param jars        les dépendances JARS, passées par le cache (empreinte
     *                    vérifiée à l'acquisition).
     * @throws IOException si le parcours d'un répertoire échoue.
     */
    EnvironnementChaud(List<Path> repertoires,
                       List<CacheBibliotheques.JarChaud> jars) throws IOException {
        this.repertoires = List.copyOf(repertoires);
        this.jars = List.copyOf(jars);
        this.paquets = new HashSet<>();
        for (Path repertoire : this.repertoires) {
            try (Stream<Path> walk = Files.walk(repertoire)) {
                walk.filter(Files::isRegularFile)
                        .filter(p -> p.toString().endsWith(".class"))
                        .forEach(p -> HeadlessCompiler.notePkg(paquets,
                                repertoire.relativize(p).toString()
                                        .replace('\\', '/')));
            }
        }
        for (CacheBibliotheques.JarChaud jar : this.jars) {
            paquets.addAll(jar.paquets());
        }
        paquets.addAll(LambdaStubs.packages());
        this.tranches = LambdaStubs.classes();
    }

    @Override
    public NameEnvironmentAnswer findType(char[][] compoundTypeName) {
        return trouver(joindre(compoundTypeName));
    }

    @Override
    public NameEnvironmentAnswer findType(char[] typeName, char[][] packageName) {
        String binaire = packageName.length == 0
                ? new String(typeName)
                : joindre(packageName) + "/" + new String(typeName);
        return trouver(binaire);
    }

    @Override
    public boolean isPackage(char[][] parentPackageName, char[] packageName) {
        String paquet = parentPackageName == null || parentPackageName.length == 0
                ? new String(packageName)
                : joindre(parentPackageName) + "/" + new String(packageName);
        return paquets.contains(paquet);
    }

    @Override
    public void cleanup() {
        // Les jars appartiennent au CACHE du processus (ils survivent à la
        // requête) ; les répertoires n'ont rien à fermer.
    }

    /**
     * Cherche un type par son nom binaire : répertoires d'abord (une classe
     * fraîchement compilée gagne sur une copie périmée d'un jar), jars du
     * cache ensuite, tranches lambda embarquées en dernier recours.
     */
    private NameEnvironmentAnswer trouver(String binaireBarres) {
        String entre = binaireBarres + ".class";
        for (Path repertoire : repertoires) {
            Path classe = repertoire.resolve(entre);
            if (!Files.isRegularFile(classe)) {
                continue;
            }
            try {
                byte[] octets = Files.readAllBytes(classe);
                return HeadlessCompiler.reponse(octets, entre);
            } catch (IOException ignored) {
                // Entrée illisible : la recherche continue.
            }
        }
        for (CacheBibliotheques.JarChaud jar : jars) {
            NameEnvironmentAnswer reponse = jar.chercher(entre);
            if (reponse != null) {
                return reponse;
            }
        }
        byte[] tranche = tranches.get(entre);
        return tranche == null ? null : HeadlessCompiler.reponse(tranche, entre);
    }

    private static String joindre(char[][] parties) {
        StringBuilder texte = new StringBuilder();
        for (int i = 0; i < parties.length; i++) {
            if (i > 0) {
                texte.append('/');
            }
            texte.append(parties[i]);
        }
        return texte.toString();
    }
}

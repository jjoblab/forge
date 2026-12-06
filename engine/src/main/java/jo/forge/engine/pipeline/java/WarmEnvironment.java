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
 * passent par le {@link JarCache} du processus.
 *
 * <p><b>Isolation</b> : un environnement est construit POUR UNE REQUÊTE —
 * ses répertoires (les classes des modules frères, qui changent à chaque
 * build) y sont lus à jour, ses listes viennent de la requête. Seuls les
 * jars immuables partagent leurs lecteurs d'une requête à l'autre : une
 * requête ne voit jamais l'état d'une autre.</p>
 */
final class WarmEnvironment implements INameEnvironment {

    private final List<Path> directories;
    private final List<JarCache.CachedJar> jars;
    private final Set<String> packages;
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
    WarmEnvironment(List<Path> directories,
                       List<JarCache.CachedJar> jars) throws IOException {
        this.directories = List.copyOf(directories);
        this.jars = List.copyOf(jars);
        this.packages = new HashSet<>();
        for (Path directory : this.directories) {
            try (Stream<Path> walk = Files.walk(directory)) {
                walk.filter(Files::isRegularFile)
                        .filter(p -> p.toString().endsWith(".class"))
                        .forEach(p -> HeadlessCompiler.notePkg(packages,
                                directory.relativize(p).toString()
                                        .replace('\\', '/')));
            }
        }
        for (JarCache.CachedJar jar : this.jars) {
            packages.addAll(jar.packages());
        }
        packages.addAll(LambdaStubs.packages());
        this.tranches = LambdaStubs.classes();
    }

    @Override
    public NameEnvironmentAnswer findType(char[][] compoundTypeName) {
        return trouver(joindre(compoundTypeName));
    }

    @Override
    public NameEnvironmentAnswer findType(char[] typeName, char[][] packageName) {
        String binary = packageName.length == 0
                ? new String(typeName)
                : joindre(packageName) + "/" + new String(typeName);
        return trouver(binary);
    }

    @Override
    public boolean isPackage(char[][] parentPackageName, char[] packageName) {
        String pkg = parentPackageName == null || parentPackageName.length == 0
                ? new String(packageName)
                : joindre(parentPackageName) + "/" + new String(packageName);
        return packages.contains(pkg);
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
    private NameEnvironmentAnswer trouver(String binaryName) {
        String entry = binaryName + ".class";
        for (Path directory : directories) {
            Path className = directory.resolve(entry);
            if (!Files.isRegularFile(className)) {
                continue;
            }
            try {
                byte[] bytes = Files.readAllBytes(className);
                return HeadlessCompiler.response(bytes, entry);
            } catch (IOException ignored) {
                // Entrée illisible : la recherche continue.
            }
        }
        for (JarCache.CachedJar jar : jars) {
            NameEnvironmentAnswer response = jar.find(entry);
            if (response != null) {
                return response;
            }
        }
        byte[] tranche = tranches.get(entry);
        return tranche == null ? null : HeadlessCompiler.response(tranche, entry);
    }

    private static String joindre(char[][] parts) {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) {
                text.append('/');
            }
            text.append(parts[i]);
        }
        return text.toString();
    }
}

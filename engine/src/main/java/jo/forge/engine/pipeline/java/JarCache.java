package jo.forge.engine.pipeline.java;

import org.eclipse.jdt.internal.compiler.classfmt.ClassFileReader;
import org.eclipse.jdt.internal.compiler.env.NameEnvironmentAnswer;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Le cache de bibliothèques du travailleur chaud (chantier 1) : les
 * {@link ClassFileReader} des jars, gardés EN MÉMOIRE d'un build à l'autre.
 *
 * <p><b>Pourquoi c'est rentable</b> : la compilation interne relit et REPARSE
 * chaque classe consultée dans chaque jar du classpath — or les jars Maven
 * sont IMMUABLES (le résolveur les pose une fois pour toutes, vérifiés par
 * somme). Un module réel, 62 bibliothèques : le deuxième build ne reparse
 * rien. C'est la part « mesurer avant d'optimiser » : le banc du chantier 0 a
 * montré S3 à 3,7 s sur application-moderne, compilateur interne inclus.</p>
 *
 * <p><b>La clé, c'est l'empreinte</b> : un jar n'est réutilisé que si son
 * chemin, sa taille ET sa date de modification n'ont pas bougé — le jour où
 * un jar change au même chemin (composant plate-forme mis à jour), l'entrée
 * est ÉVICTÉE et relue. Les RÉPERTOIRES de classes (modules frères) ne sont
 * JAMAIS cachés : ils changent à chaque build.</p>
 *
 * <p><b>Partage sans contamination</b> : chaque requête du moteur reconstruit
 * ses options, ses sources et son environnement ; seules ces entrées de jars
 * immuables vivent entre les requêtes. Un {@link ClassFileReader} partagé est
 * une entrée en lecture seule pour ECJ (la liaison construit ses propres
 * attaches autour) — les builds complets des exemples, rejoués À TRAVERS le
 * travailleur par les tests, en sont la preuve continuelle.</p>
 *
 * <p><b>Sûr sur ART (API 28)</b> : {@code ZipFile} et
 * {@code readAllBytes} (26+) seulement, jamais {@code readString} (33+).</p>
 */
final class JarCache {

    /** L'instance PARTAGÉE du processus travailleur (une seule par VM). */
    static final JarCache SHARED = new JarCache();

    private final Map<Path, CachedJar> jars = new ConcurrentHashMap<>();

    JarCache() {
    }

    /**
     * Un jar entré en cache : son {@code ZipFile} reste OUVERT (les lectures
     * au fil des requêtes n'y paient plus l'ouverture), ses paquets sont
     * connus d'avance, ses lecteurs de classes s'y posent AU FIL des demandes
     * (parse à la demande, comme la compilation interne historique).
     */
    static final class CachedJar {

        private final Path jar;
        private final long size;
        private final long modification;
        private final ZipFile zip;
        private final Set<String> packages;
        private final Map<String, NameEnvironmentAnswer> parsed =
                new ConcurrentHashMap<>();

        private CachedJar(Path jar, long size, long modification, ZipFile zip,
                         Set<String> packages) {
            this.jar = jar;
            this.size = size;
            this.modification = modification;
            this.zip = zip;
            this.packages = packages;
        }

        /** Le chemin du jar (clé du cache, observabilité). */
        Path jar() {
            return jar;
        }

        /** Les paquets du jar (pour {@code isPackage} — calculés une fois). */
        Set<String> packages() {
            return packages;
        }

        /** Les lecteurs déjà parsés (observabilité : taille du cache). */
        int parsed() {
            return parsed.size();
        }

        /** Le jar disque correspond-il encore à l'entrée en cache ? */
        boolean aJour(Path file, long currentSize, long modificationActuelle) {
            return size == currentSize && modification == modificationActuelle;
        }

        /**
         * Cherche une classe dans CE jar : le lecteur parsé s'il est déjà
         * connu (le gain), sinon lecture depuis le {@code ZipFile} ouvert,
         * parse, MISE EN CACHE, retour.
         *
         * @param entryName le nom binaire avec suffixe ({@code java/lang/String.class}).
         * @return la réponse, ou {@code null} si l'entrée n'existe pas ici.
         */
        NameEnvironmentAnswer find(String entryName) {
            NameEnvironmentAnswer known = parsed.get(entryName);
            if (known != null) {
                return known;
            }
            ZipEntry entry = zip.getEntry(entryName);
            if (entry == null) {
                return null;
            }
            try {
                byte[] bytes = zip.getInputStream(entry).readAllBytes();
                NameEnvironmentAnswer response = new NameEnvironmentAnswer(
                        ClassFileReader.read(new ByteArrayInputStream(bytes),
                                entryName), null);
                parsed.put(entryName, response);
                return response;
            } catch (Exception unreadable) {
                // Entrée illisible : la recherche continue ailleurs, comme le
                // passage historique.
                return null;
            }
        }
    }

    /**
     * Le jar du cache pour ce chemin — réutilisé si l'empreinte (taille,
     * date) correspond, EVICTÉ et rouvert sinon. Un jar illisible rend une
     * entrée VIDE (paquets vides, aucune classe) : la compilation le dira
     * nommément par ses propres diagnostics, comme le passage historique.
     *
     * @param jar le jar du classpath de la requête.
     * @return l'entrée du cache (jamais nulle).
     */
    CachedJar acquire(Path jar) {
        // Clé NORMALISÉE : le même jar désigné par un chemin relatif ou
        // absolu ne doit payer qu'UNE entrée de cache.
        Path key = jar.toAbsolutePath().normalize();
        long size;
        long modification;
        try {
            size = Files.size(key);
            modification = Files.getLastModifiedTime(key).toMillis();
        } catch (IOException unreadable) {
            size = -1;
            modification = -1;
        }
        CachedJar known = jars.get(key);
        if (known != null && (size < 0 || known.aJour(key, size, modification))) {
            return known;
        }
        if (known != null) {
            closeQuietly(known);
            jars.remove(key);
        }
        CachedJar fresh = open(key, size, modification);
        jars.put(key, fresh);
        return fresh;
    }

    /**
     * Ouvre un jar et note ses paquets (une seule fois par empreinte). Les
     * empreintes MESURÉES par {@link #acquerir} sont stockées : elles sont la
     * condition de réutilisation au prochain passage.
     */
    private static CachedJar open(Path jar, long size, long modification) {
        Set<String> packages = new HashSet<>();
        ZipFile zip = null;
        try {
            zip = new ZipFile(jar.toFile());
            // Seuls les NOMS de paquets comptent (v0.4.7 : matérialiser les
            // entrées ne faisait que charger le tas).
            zip.stream()
                    .filter(e -> !e.isDirectory())
                    .forEach(e -> HeadlessCompiler.notePkg(packages, e.getName()));
        } catch (IOException unreadable) {
            // Jar absent ou corrompu : entrée VIDE, la requête le dira.
            if (zip != null) {
                try {
                    zip.close();
                } catch (IOException ignored) {
                    // Déjà mort.
                }
                zip = null;
            }
        }
        return new CachedJar(jar.toAbsolutePath().normalize(),
                size, modification, zip, packages);
    }

    /**
     * Le nombre de jars en cache (la ligne d'observabilité du moteur :
     * « travailleur chaud (cache : N bibliothèques) »).
     */
    int jarCount() {
        return jars.size();
    }

    /** Le nombre de lecteurs de classes parsés et gardés. */
    int readerCount() {
        int total = 0;
        for (CachedJar entry : jars.values()) {
            total += entry.parsed();
        }
        return total;
    }

    /**
     * Vide TOUT le cache (pression mémoire relayée, garde des 75 %) : les
     * {@code ZipFile} se ferment, les lecteurs partent — le prochain build
     * les relira, honnêtement plus lentement.
     */
    void clear() {
        for (CachedJar entry : jars.values()) {
            closeQuietly(entry);
        }
        jars.clear();
    }

    private static void closeQuietly(CachedJar entry) {
        try {
            if (entry.zip != null) {
                entry.zip.close();
            }
        } catch (IOException ignored) {
            // Fermeture au mieux : l'entrée part de toute façon.
        }
    }
}

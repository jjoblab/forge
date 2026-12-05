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
final class CacheBibliotheques {

    /** L'instance PARTAGÉE du processus travailleur (une seule par VM). */
    static final CacheBibliotheques PARTAGE = new CacheBibliotheques();

    private final Map<Path, JarChaud> jars = new ConcurrentHashMap<>();

    CacheBibliotheques() {
    }

    /**
     * Un jar entré en cache : son {@code ZipFile} reste OUVERT (les lectures
     * au fil des requêtes n'y paient plus l'ouverture), ses paquets sont
     * connus d'avance, ses lecteurs de classes s'y posent AU FIL des demandes
     * (parse à la demande, comme la compilation interne historique).
     */
    static final class JarChaud {

        private final Path jar;
        private final long taille;
        private final long modification;
        private final ZipFile zip;
        private final Set<String> paquets;
        private final Map<String, NameEnvironmentAnswer> lus =
                new ConcurrentHashMap<>();

        private JarChaud(Path jar, long taille, long modification, ZipFile zip,
                         Set<String> paquets) {
            this.jar = jar;
            this.taille = taille;
            this.modification = modification;
            this.zip = zip;
            this.paquets = paquets;
        }

        /** Le chemin du jar (clé du cache, observabilité). */
        Path jar() {
            return jar;
        }

        /** Les paquets du jar (pour {@code isPackage} — calculés une fois). */
        Set<String> paquets() {
            return paquets;
        }

        /** Les lecteurs déjà parsés (observabilité : taille du cache). */
        int lus() {
            return lus.size();
        }

        /** Le jar disque correspond-il encore à l'entrée en cache ? */
        boolean aJour(Path fichier, long tailleActuelle, long modificationActuelle) {
            return taille == tailleActuelle && modification == modificationActuelle;
        }

        /**
         * Cherche une classe dans CE jar : le lecteur parsé s'il est déjà
         * connu (le gain), sinon lecture depuis le {@code ZipFile} ouvert,
         * parse, MISE EN CACHE, retour.
         *
         * @param entre le nom binaire avec suffixe ({@code java/lang/String.class}).
         * @return la réponse, ou {@code null} si l'entrée n'existe pas ici.
         */
        NameEnvironmentAnswer chercher(String entre) {
            NameEnvironmentAnswer connu = lus.get(entre);
            if (connu != null) {
                return connu;
            }
            ZipEntry entree = zip.getEntry(entre);
            if (entree == null) {
                return null;
            }
            try {
                byte[] octets = zip.getInputStream(entree).readAllBytes();
                NameEnvironmentAnswer reponse = new NameEnvironmentAnswer(
                        ClassFileReader.read(new ByteArrayInputStream(octets),
                                entre), null);
                lus.put(entre, reponse);
                return reponse;
            } catch (Exception illisible) {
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
    JarChaud acquerir(Path jar) {
        // Clé NORMALISÉE : le même jar désigné par un chemin relatif ou
        // absolu ne doit payer qu'UNE entrée de cache.
        Path cle = jar.toAbsolutePath().normalize();
        long taille;
        long modification;
        try {
            taille = Files.size(cle);
            modification = Files.getLastModifiedTime(cle).toMillis();
        } catch (IOException illisible) {
            taille = -1;
            modification = -1;
        }
        JarChaud connu = jars.get(cle);
        if (connu != null && (taille < 0 || connu.aJour(cle, taille, modification))) {
            return connu;
        }
        if (connu != null) {
            fermerQuietly(connu);
            jars.remove(cle);
        }
        JarChaud frais = ouvrir(cle, taille, modification);
        jars.put(cle, frais);
        return frais;
    }

    /**
     * Ouvre un jar et note ses paquets (une seule fois par empreinte). Les
     * empreintes MESURÉES par {@link #acquerir} sont stockées : elles sont la
     * condition de réutilisation au prochain passage.
     */
    private static JarChaud ouvrir(Path jar, long taille, long modification) {
        Set<String> paquets = new HashSet<>();
        ZipFile zip = null;
        try {
            zip = new ZipFile(jar.toFile());
            // Seuls les NOMS de paquets comptent (v0.4.7 : matérialiser les
            // entrées ne faisait que charger le tas).
            zip.stream()
                    .filter(e -> !e.isDirectory())
                    .forEach(e -> HeadlessCompiler.notePkg(paquets, e.getName()));
        } catch (IOException illisible) {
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
        return new JarChaud(jar.toAbsolutePath().normalize(),
                taille, modification, zip, paquets);
    }

    /**
     * Le nombre de jars en cache (la ligne d'observabilité du moteur :
     * « travailleur chaud (cache : N bibliothèques) »).
     */
    int nombreJars() {
        return jars.size();
    }

    /** Le nombre de lecteurs de classes parsés et gardés. */
    int nombreLecteurs() {
        int total = 0;
        for (JarChaud entre : jars.values()) {
            total += entre.lus();
        }
        return total;
    }

    /**
     * Vide TOUT le cache (pression mémoire relayée, garde des 75 %) : les
     * {@code ZipFile} se ferment, les lecteurs partent — le prochain build
     * les relira, honnêtement plus lentement.
     */
    void vider() {
        for (JarChaud entre : jars.values()) {
            fermerQuietly(entre);
        }
        jars.clear();
    }

    private static void fermerQuietly(JarChaud entre) {
        try {
            if (entre.zip != null) {
                entre.zip.close();
            }
        } catch (IOException ignored) {
            // Fermeture au mieux : l'entrée part de toute façon.
        }
    }
}

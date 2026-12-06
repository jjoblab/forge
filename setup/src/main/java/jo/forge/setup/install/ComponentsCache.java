package jo.forge.setup.install;

import jo.forge.json.Json;
import jo.forge.setup.manifest.ComponentManifest;
import jo.forge.setup.util.Files2;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * Cache des composants déjà installés, partagé entre toutes les versions du moteur —
 * le mécanisme d'économie de données mobiles (v0.2.9).
 *
 * <p>Problème : chaque publication du moteur re-distribuait TOUT ses composants, y
 * compris {@code platform-34} (~50 Mo) et {@code aapt2-&lt;abi&gt;} dont le contenu
 * n'avait pas changé — l'appareil re-téléchargeait l'intégralité à chaque mise à
 * jour. Solution : les fichiers extraits d'un composant sont conservés sous
 * {@code forge/cache/composants/&lt;empreinte&gt;/contenu}, la clé étant l'EMPREINTE
 * DE CONTENU du composant (identité des fichiers extraits, indépendante de la
 * version et de l'archive — voir {@code EmpreinteContenu}). Une installation
 * ultérieure qui réclame un composant de même empreinte lie ces fichiers par lien
 * dur (repli : copie locale) au lieu de télécharger : zéro octet réseau.</p>
 *
 * <p>Règles de sécurité :
 * <ul>
 *   <li>l'empreinte vient du manifeste SIGNÉ — un contenu différent a une empreinte
 *       différente, le cache ne peut jamais servir un contenu que le manifeste
 *       n'annonce pas ;</li>
 *   <li>chaque fichier est vérifié par sa somme SHA-256 avant réutilisation
 *       (intégrité locale — un cache altéré redevient un simple échec de
 *       réutilisation, jamais une installation corrompue) ;</li>
 *   <li>le marqueur {@code entree.json} est écrit EN DERNIER et atomiquement : une
 *       entrée sans marqueur ou au marqueur illisible est invalide ;</li>
 *   <li>toute erreur de cache est silencieusement dégradée : le composant est
 *       téléchargé comme si le cache n'existait pas.</li>
 * </ul></p>
 *
 * <p>Le cache survit aux mises à jour ET aux désinstallations du moteur (c'est son
 * but) ; la purge est explicite ({@link #purger()}, via le bouton dédié de la
 * coquille). Les fichiers du cache sont partagés par lien dur avec les moteurs
 * installés : supprimer un moteur ne supprime pas le cache, et réciproquement.</p>
 */
final class ComponentsCache {

    /** Nom du marqueur d'entrée (sa présence valide l'entrée). */
    private static final String MARKER = "entree.json";

    /** Répertoire des fichiers extraits dans une entrée. */
    private static final String CONTENU = "contenu";

    /** Racine du cache ({@code forge/cache/composants}). */
    private final Path root;

    /**
     * Crée le gestionnaire du cache d'un ForgeHome.
     *
     * @param racine répertoire racine du cache.
     */
    ComponentsCache(Path root) {
        this.root = root;
    }

    /**
     * Une entrée de cache valide : les fichiers du composant, prêts à lier.
     *
     * @param id         identifiant du composant peuplant l'entrée (information).
     * @param version    version du composant (information).
     * @param empreinte  empreinte de contenu (clé du cache).
     * @param fichiers   chemins relatifs vers sommes SHA-256.
     */
    record Entered(String id, String version, String fingerprint,
                  Map<String, String> files) {

        /**
         * Valide l'entrée.
         */
        Entered {
            files = files == null ? Map.of() : Map.copyOf(files);
        }
    }

    /**
     * Indique si le cache détient ce composant, sain et complet : marqueur présent,
     * empreinte identique, chaque fichier présent avec sa somme. C'est la frontière
     * de confiance de la réutilisation — un cache altéré rend {@code null}, jamais
     * une entrée douteuse.
     *
     * @param composant composant voulu (l'empreinte vient du manifeste signé).
     * @return l'entrée saine, ou {@code null} (absente, sans empreinte ou altérée).
     */
    Entered enteredSaine(ComponentManifest component) {
        if (component.fingerprint() == null) {
            return null; // Manifeste antérieur à v0.2.9 : pas d'identité de contenu.
        }
        Entered entered = readMarker(component.fingerprint());
        if (entered == null || !entered.fingerprint().equals(component.fingerprint())
                || entered.files().isEmpty()) {
            return null;
        }
        for (Map.Entry<String, String> file : entered.files().entrySet()) {
            Path path = root.resolve(component.fingerprint()).resolve(CONTENU)
                    .resolve(file.getKey());
            if (!Files.isRegularFile(path)) {
                return null;
            }
            try {
                if (!Files2.sha256(path).equals(file.getValue())) {
                    return null;
                }
            } catch (IOException unreadable) {
                return null;
            }
        }
        return entered;
    }

    /**
     * Lie les fichiers d'une entrée dans le staging d'installation. Repli copie
     * locale si le système de fichiers refuse les liens durs ; tout échec rend
     * {@code false} — l'appelant retombe sur le téléchargement (l'extraction
     * écrase les fichiers déjà liés, un échec à mi-chemin est donc sans effet).
     *
     * @param empreinte empreinte de l'entrée (d'une {@link #entréeSaine} vérifiée).
     * @param staging   répertoire de préparation de l'installation.
     * @param fichiers  chemins relatifs vers sommes (ceux de l'entrée).
     * @return {@code true} si tous les fichiers sont en place.
     */
    boolean linkIn(String fingerprint, Path staging, Map<String, String> files) {
        Path content = root.resolve(fingerprint).resolve(CONTENU);
        for (String path : files.keySet()) {
            Path source = content.resolve(path);
            Path destination = staging.resolve(path);
            try {
                Files.createDirectories(destination.getParent());
                if (!copyOrLink(source, destination)) {
                    return false;
                }
            } catch (IOException failure) {
                return false;
            }
        }
        return true;
    }

    /**
     * Peuple le cache depuis les fichiers d'un composant fraîchement extrait (ou
     * d'un moteur précédent, pour l'amorçage). Best effort : toute erreur nettoie
     * l'entrée et rend silencieusement la main — le cache est une optimisation,
     * jamais une dépendance. Une entrée existante est RECONSTRUITE (et non
     * conservée) : une entrée altérée — marqueur présent, fichier falsifié — doit
     * pouvoir être réparée par le passage suivant, et reconstruire ne coûte que
     * des liens durs locaux.
     *
     * @param composant composant dont les fichiers viennent d'être posés.
     * @param source    répertoire où lisent les fichiers ({@code chemin} relatifs).
     * @param fichiers  chemins relatifs vers sommes (fichiers du composant).
     */
    void peupler(ComponentManifest component, Path source, Map<String, String> files) {
        if (component.fingerprint() == null || files.isEmpty()) {
            return;
        }
        Path entered = root.resolve(component.fingerprint());
        try {
            restoreWriting(entered);
            Files2.removeRecursivement(entered);
            Path content = entered.resolve(CONTENU);
            for (String path : files.keySet()) {
                Path origin = source.resolve(path);
                Path target = content.resolve(path);
                Files.createDirectories(target.getParent());
                if (!copyOrLink(origin, target)) {
                    throw new IOException("copie impossible : " + path);
                }
            }
            Files2.writeAtomic(entered.resolve(MARKER), jo.forge.json.Json.write(
                    java.util.Map.of(
                            "id", component.id(),
                            "version", component.version(),
                            "empreinte", component.fingerprint(),
                            "fichiers", new java.util.LinkedHashMap<>(files)))
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (Exception failure) {
            // Optimisation échouée : nettoyer et continuer sans cache.
            restoreWriting(entered);
            Files2.removeRecursivement(entered);
        }
    }

    /**
     * Purge tout le cache (bouton explicite de la coquille).
     *
     * @return {@code true} si le cache a été supprimé (ou n'existait pas).
     */
    boolean purge() {
        restoreWriting(root);
        return Files2.removeRecursivement(root);
    }

    /**
     * Taille totale du cache sur disque (affichage de la coquille).
     *
     * @return la taille en octets, 0 si le cache est vide.
     */
    long size() {
        if (!Files.isDirectory(root)) {
            return 0;
        }
        long total = 0;
        try (var paths = Files.walk(root)) {
            total = paths.filter(Files::isRegularFile)
                    .mapToLong(path -> {
                        try {
                            return Files.size(path);
                        } catch (IOException ignored) {
                            return 0;
                        }
                    }).sum();
        } catch (IOException ignored) {
            // Taille indicative : une erreur de parcours vaut zéro.
        }
        return total;
    }

    // ---- Aides -------------------------------------------------------------

    /**
     * Lit le marqueur d'une entrée ; toute anomalie rend {@code null} (entrée
     * inexistante ou incomplète — jamais un état douteux).
     */
    private Entered readMarker(String fingerprint) {
        Path marker = root.resolve(fingerprint).resolve(MARKER);
        if (!Files.isRegularFile(marker)) {
            return null;
        }
        try {
            Object root = Json.parse(Files.readString(marker));
            if (!(root instanceof Map<?, ?> object)
                    || !(object.get("empreinte") instanceof String read)
                    || !read.equals(fingerprint)) {
                return null;
            }
            java.util.Map<String, String> files = new java.util.LinkedHashMap<>();
            if (object.get("fichiers") instanceof Map<?, ?> map) {
                for (Map.Entry<?, ?> file : map.entrySet()) {
                    files.put(String.valueOf(file.getKey()),
                            String.valueOf(file.getValue()));
                }
            }
            return new Entered(String.valueOf(object.get("id")),
                    String.valueOf(object.get("version")), read, files);
        } catch (Exception unreadable) {
            return null;
        }
    }

    /**
     * Pose un fichier par lien dur (aucun octet dupliqué sur disque), avec repli
     * copie si le système de fichiers refuse.
     *
     * @return {@code true} si le fichier est en place.
     */
    private static boolean copyOrLink(Path source, Path destination) throws IOException {
        if (!Files.isRegularFile(source)) {
            return false;
        }
        try {
            Files.createLink(destination, source);
            return true;
        } catch (IOException | UnsupportedOperationException withoutLink) {
            Files.copy(source, destination,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            return true;
        }
    }

    /**
     * Rétablit l'écriture sur un arbre du cache avant remplacement ou suppression
     * (les fichiers liés dans un moteur installé sont en lecture seule, et le lien
     * dur partage le mode avec le cache).
     */
    private static void restoreWriting(Path root) {
        if (!Files.exists(root)) {
            return;
        }
        try (var paths = Files.walk(root)) {
            for (Path path : (Iterable<Path>) paths::iterator) {
                path.toFile().setWritable(true, true);
            }
        } catch (IOException ignored) {
            // La suppression qui suit remontera l'erreur réelle.
        }
    }
}

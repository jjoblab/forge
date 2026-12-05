package jo.forge.engine.deps;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * Cache de résolution : réplique de la disposition d'un dépôt Maven — le cache EST le
 * dépôt hors ligne.
 *
 * <p>Disposition : {@code <racine>/<groupe en chemin>/<artefact>/<version>/…}. Les
 * écritures sont atomiques (temporaire + renommage, jamais de fichier à moitié écrit).
 * Les échecs de téléchargement définitifs (404) sont mémorisés par un marqueur horodaté
 * avec une durée de vie : un dépôt qui n'a pas l'artefact n'est pas réinterrogé en
 * boucle, mais un artefact publié entre-temps finit par être vu.</p>
 *
 * <p><b>Constat C1 du rapport d'analyse</b> : le marqueur porte désormais
 * l'EMPREINTE de la liste des dépôts essayés — ajouter un dépôt (ex.
 * {@code maven { url "https://jitpack.io" }}) débloque la dépendance
 * IMMÉDIATEMENT, plus sept jours plus tard. La durée de vie passe de 7 jours
 * à 24 heures, l'alignement du moteur de référence pour les modules
 * manquants.</p>
 *
 * <p>Différence assumée avec le moteur de référence : notre cache est conforme à la
 * disposition Maven (la leur aussi), mais chaque artefact pose un marqueur d'intégrité
 * (somme vérifiée au téléchargement) — voir {@code HttpTransport}.</p>
 */
public final class ResolverCache {

    /**
     * Durée de vie d'un marqueur « introuvable » avant nouvel essai (constat C1 :
     * 24 h, l'alignement du moteur de référence — 7 jours laissaient un dépôt
     * ajouté inopérant pendant une semaine).
     */
    static final Duration TTL_NEGATIVE = Duration.ofHours(24);

    private final Path root;

    /**
     * Crée le cache.
     *
     * @param racine répertoire racine du cache (créé s'il manque).
     */
    public ResolverCache(Path root) {
        this.root = root;
    }

    /**
     * Chemin du POM d'une coordonnée.
     *
     * @param coordonnée la coordonnée.
     * @return le chemin dans le cache.
     */
    public Path pathPom(Coordinate coordinate) {
        return directory(coordinate).resolve(
                coordinate.artifact() + "-" + coordinate.version() + ".pom");
    }

    /**
     * Chemin de l'artefact (jar) d'une coordonnée.
     *
     * @param coordonnée la coordonnée.
     * @return le chemin dans le cache.
     */
    public Path pathArtefact(Coordinate coordinate) {
        return pathArtefact(coordinate, ".jar");
    }

    /**
     * Chemin de l'artefact d'une coordonnée pour une extension donnée
     * ({@code .jar} ou {@code .aar}) — l'artefact est mis en cache sous son nom
     * Maven conventionnel, quelle que soit l'URL réelle du téléchargement (les
     * fichiers de variante Gradle portent d'autres noms, ex. {@code ui-release.aar}).
     *
     * @param coordonnée la coordonnée.
     * @param extension  {@code ".jar"} ou {@code ".aar"}.
     * @return le chemin dans le cache.
     */
    public Path pathArtefact(Coordinate coordinate, String extension) {
        return directory(coordinate).resolve(
                coordinate.artifact() + "-" + coordinate.version() + extension);
    }

    /**
     * Indique si l'artefact (jar) est en cache.
     *
     * @param coordonnée la coordonnée.
     * @return {@code true} si présent.
     */
    public boolean aArtefact(Coordinate coordinate) {
        return aArtefact(coordinate, ".jar");
    }

    /**
     * Indique si l'artefact d'une extension donnée est en cache.
     *
     * @param coordonnée la coordonnée.
     * @param extension  {@code ".jar"} ou {@code ".aar"}.
     * @return {@code true} si présent.
     */
    public boolean aArtefact(Coordinate coordinate, String extension) {
        return Files.isRegularFile(pathArtefact(coordinate, extension));
    }

    /**
     * Répertoire de version d'une coordonnée (public pour l'explosion AAR à
     * côté de l'archive, dans la réplique Maven du cache).
     *
     * @param coordonnée la coordonnée.
     * @return le répertoire (créé s'il manque).
     */
    public Path directoryOf(Coordinate coordinate) {
        return directory(coordinate);
    }

    /**
     * Chemin des métadonnées de module Gradle ({@code .module}) d'une coordonnée.
     *
     * @param coordonnée la coordonnée.
     * @return le chemin dans le cache.
     */
    public Path pathModule(Coordinate coordinate) {
        return directory(coordinate).resolve(
                coordinate.artifact() + "-" + coordinate.version() + ".module");
    }

    /**
     * Indique si les métadonnées de module Gradle sont en cache.
     *
     * @param coordonnée la coordonnée.
     * @return {@code true} si présentes.
     */
    public boolean aModule(Coordinate coordinate) {
        return Files.isRegularFile(pathModule(coordinate));
    }

    /**
     * Écrit des métadonnées de module Gradle dans le cache de façon atomique.
     *
     * @param coordonnée la coordonnée.
     * @param contenu    le flux JSON (fermé par l'appelant).
     * @return le chemin écrit.
     * @throws IOException si l'écriture échoue.
     */
    public Path writeModule(Coordinate coordinate, InputStream contenu) throws IOException {
        return writingAtomic(pathModule(coordinate), contenu);
    }

    /**
     * Répertoire d'explosion d'un AAR dans le cache (frère de l'archive).
     *
     * @param coordonnée la coordonnée.
     * @return le chemin du répertoire {@code <artefact>-<version>-exploded}.
     */
    public Path directoryExplosion(Coordinate coordinate) {
        return directory(coordinate).resolve(
                coordinate.artifact() + "-" + coordinate.version() + "-exploded");
    }

    /**
     * Indique si le POM est en cache.
     *
     * @param coordonnée la coordonnée.
     * @return {@code true} si présent.
     */
    public boolean aPom(Coordinate coordinate) {
        return Files.isRegularFile(pathPom(coordinate));
    }

    /**
     * Écrit un POM dans le cache de façon atomique.
     *
     * @param coordonnée la coordonnée.
     * @param contenu    le flux XML (fermé par l'appelant).
     * @return le chemin écrit.
     * @throws IOException si l'écriture échoue.
     */
    public Path writePom(Coordinate coordinate, InputStream contenu) throws IOException {
        return writingAtomic(pathPom(coordinate), contenu);
    }

    /**
     * Écrit un artefact dans le cache de façon atomique.
     *
     * @param coordonnée la coordonnée.
     * @param contenu    le flux binaire (fermé par l'appelant).
     * @return le chemin écrit.
     * @throws IOException si l'écriture échoue.
     */
    public Path writeArtefact(Coordinate coordinate, InputStream contenu)
            throws IOException {
        return writingAtomic(pathArtefact(coordinate), contenu);
    }

    /**
     * Mémorise un échec définitif (introuvable) pour cette coordonnée, LIÉ à la
     * liste des dépôts essayés (constat C1) : le marqueur porte leur empreinte
     * — une AUTRE liste de dépôts (un dépôt ajouté) ne le lit pas.
     *
     * @param coordonnée la coordonnée.
     * @param sorte      {@code "pom"}, {@code "module"} ou {@code "jar"}
     *                   (marqueurs distincts).
     * @param dépôts     les dépôts essayés (l'empreinte les mémorise).
     */
    public void markIntrouvable(Coordinate coordinate, String kind,
                                List<String> repositories) {
        try {
            Files.createDirectories(directory(coordinate));
            Files.writeString(directory(coordinate).resolve("introuvable-" + kind),
                    Instant.now().toEpochMilli() + "\n" + fingerprint(repositories));
        } catch (IOException ignored) {
            // Le marqueur est une optimisation, pas une obligation.
        }
    }

    /**
     * Mémorise un échec définitif SANS liaison de dépôts (forme héritée).
     *
     * @param coordonnée la coordonnée.
     * @param sorte      {@code "pom"}, {@code "module"} ou {@code "jar"}.
     */
    public void markIntrouvable(Coordinate coordinate, String kind) {
        try {
            Files.createDirectories(directory(coordinate));
            Files.writeString(directory(coordinate).resolve("introuvable-" + kind),
                    Long.toString(Instant.now().toEpochMilli()));
        } catch (IOException ignored) {
            // Le marqueur est une optimisation, pas une obligation.
        }
    }

    /**
     * Indique si la coordonnée a été marquée introuvable récemment POUR CES
     * DÉPÔTS (constat C1) : un marqueur posé avec une AUTRE liste de dépôts
     * (avant l'ajout de jitpack, par exemple) ne bloque pas la nouvelle
     * tentative.
     *
     * @param coordonnée la coordonnée.
     * @param sorte      {@code "pom"}, {@code "module"} ou {@code "jar"}.
     * @param dépôts     les dépôts de la résolution courante.
     * @return {@code true} si un marqueur récent, POSÉ POUR CES DÉPÔTS, existe.
     */
    public boolean markedIntrouvableRecently(Coordinate coordinate, String kind,
                                              List<String> repositories) {
        Path marker = directory(coordinate).resolve("introuvable-" + kind);
        if (!Files.isRegularFile(marker)) {
            return false;
        }
        try {
            String[] lines = Files.readString(marker).trim().split("\n");
            Instant timestamp = Instant.ofEpochMilli(Long.parseLong(lines[0].trim()));
            if (!Instant.now().isBefore(timestamp.plus(TTL_NEGATIVE))) {
                return false; // Expiré : on retente.
            }
            // Marqueur AVEC empreinte (C1) : il ne lie que sa propre liste.
            if (lines.length >= 2
                    && !lines[1].trim().equals(fingerprint(repositories))) {
                return false; // Autre liste (dépôt ajouté) : on retente.
            }
            return true;
        } catch (Exception unreadable) {
            return false; // Marqueur illisible : on retente.
        }
    }

    /**
     * Indique si la coordonnée a été marquée introuvable récemment (forme
     * héritée, sans liaison de dépôts).
     *
     * @param coordonnée la coordonnée.
     * @param sorte      {@code "pom"}, {@code "module"} ou {@code "jar"}.
     * @return {@code true} si un marqueur récent existe.
     */
    public boolean markedIntrouvableRecently(Coordinate coordinate, String kind) {
        return markedIntrouvableRecently(coordinate, kind, List.of());
    }

    /**
     * L'empreinte d'une liste de dépôts (constat C1) : les dépôts joints,
     * triés — une liste réordonnée est la MÊME liste de résolution.
     */
    private static String fingerprint(List<String> repositories) {
        List<String> sorted = new java.util.ArrayList<>(repositories);
        java.util.Collections.sort(sorted);
        return Integer.toHexString(String.join("\n", sorted).hashCode());
    }

    /**
     * Répertoire de version d'une coordonnée (créé s'il manque).
     */
    private Path directory(Coordinate coordinate) {
        Path directory = root
                .resolve(coordinate.group().replace('.', '/'))
                .resolve(coordinate.artifact())
                .resolve(coordinate.version());
        try {
            Files.createDirectories(directory);
        } catch (IOException e) {
            throw new ResolverException("Cache de dépendances non créable : " + directory
                    + " (" + e.getMessage() + ")", e);
        }
        return directory;
    }

    /**
     * Écriture atomique : temporaire caché puis renommage ; le temporaire est détruit
     * à l'échec.
     *
     * <p>Correctif v0.4.2 : le temporaire est UNIQUE par écriture — deux tâches
     * parallèles peuvent écrire la même coordonnée (le POM de la stdlib résolu
     * par deux modules d'un projet) ; un temporaire partagé faisait s'entrelacer
     * deux flux dans le même {@code .part} (somme invalide, échec de build).</p>
     */
    private static Path writingAtomic(Path target, InputStream contenu)
            throws IOException {
        Files.createDirectories(target.getParent());
        Path temporary = Files.createTempFile(target.getParent(),
                target.getFileName().toString(), ".part");
        try {
            try (var exited = Files.newOutputStream(temporary)) {
                contenu.transferTo(exited);
            }
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException stepAtomic) {
                // Système de fichiers sans renommage atomique : repli sur move simple.
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
            return target;
        } catch (IOException failure) {
            Files.deleteIfExists(temporary);
            throw failure;
        }
    }

    /**
     * Liste les jars du cache pour une coordonnée (diagnostics et tests).
     *
     * @param coordonnée la coordonnée.
     * @return les chemins (ici, un seul artefact principal).
     */
    public List<Path> jarsOf(Coordinate coordinate) {
        return aArtefact(coordinate) ? List.of(pathArtefact(coordinate)) : List.of();
    }
}

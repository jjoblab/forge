package jo.forge.engine.model;

import jo.forge.engine.EngineVersion;
import jo.forge.engine.gradle.GradleModelBuilder;
import jo.forge.engine.importgradle.ImportGradle;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Properties;
import java.util.stream.Stream;

/**
 * Chargeur du modèle d'un projet (lots L0 puis L4) : LA porte d'entrée du
 * moteur pour lire le modèle — les scripts Gradle s'ils existent,
 * {@code forge.json} en repli.
 *
 * <p>Précédence (rapport §6.5) : un répertoire qui contient
 * {@code settings.gradle} ou {@code settings.gradle.kts} est un projet
 * Gradle — ses scripts sont la source du modèle (décision D-24, import
 * statique : aucun code n'est évalué). S'il contient AUSSI un
 * {@code forge.json}, les scripts gagnent et un avertissement le dit.
 * Sans scripts Gradle, {@code forge.json} reste lu, AVEC un avertissement
 * de dépréciation (depuis v0.3.0, lot L4 — il cessera d'être lu à la
 * v0.5.0 : migrez les exemples et projets vers des scripts Gradle).</p>
 *
 * <p><b>Cache dérivé</b> (lot L4, rapport §6.5) : le modèle importé est
 * écrit en {@code .forge/model/<sha256>.json} (via {@link ModelCodec#write}
 * — diagnostique, diffable) avec ses avertissements en
 * {@code <sha256>.warnings.txt}. La clé hache TOUS les scripts d'entrée
 * (settings, build racine et modules, {@code gradle.properties},
 * {@code gradle/libs.versions.toml}) ET la version du moteur (un import
 * d'une version différente ne relit pas un cache d'une autre). JETABLE :
 * un répertoire effaçable ne change jamais la source de vérité — les
 * scripts restent la seule source, le cache ne fait qu'éviter de
 * ré-analyser.</p>
 *
 * <p><b>Mode strict</b> ({@code forge.strict=true} dans le
 * {@code gradle.properties} du projet, lot L4, rapport §6.4) : chaque
 * avertissement d'import (dépendance, plugin ou valeur non résolus)
 * devient une ERREUR de build — recommandé en CI. Sans lui, les
 * avertissements partent en WARN sur le canal, après rédaction des
 * secrets.</p>
 */
public final class ProjectModelLoader {

    /** Fichiers de réglages Gradle, par ordre de préférence. */
    private static final String[] SETTINGS_FILES = {"settings.gradle", "settings.gradle.kts"};

    private ProjectModelLoader() {
    }

    /**
     * Un modèle chargé, avec les avertissements de sa lecture.
     *
     * @param model     le modèle validé.
     * @param warnings  les avertissements (source du modèle, constructions
     *                  non reconnues) — éventuellement vide.
     */
    public record LoadedModel(ForgeModel model, List<String> warnings) {

        /** Fige la liste des avertissements. */
        public LoadedModel {
            warnings = warnings == null ? List.of() : List.copyOf(warnings);
        }
    }

    /**
     * Charge le modèle d'un projet : scripts Gradle s'ils existent (avec le
     * cache dérivé), sinon {@code forge.json} (déprécié).
     *
     * @param projectRoot racine du projet.
     * @return le modèle et les avertissements de lecture.
     * @throws ModelException si aucune source n'est lisible, si le contenu
     *                        est invalide, ou si le mode strict
     *                        ({@code forge.strict=true}) rencontre un
     *                        avertissement d'import.
     */
    public static LoadedModel load(Path projectRoot) {
        if (settingsFile(projectRoot) != null) {
            return loadFromGradleScripts(projectRoot);
        }
        // Repli hérité : forge.json, déprécié depuis v0.3.0 (lot L4) — il
        // cessera d'être lu à la v0.5.0 ; l'avertissement le dit, jamais un
        // silence.
        List<String> warnings = new ArrayList<>();
        warnings.add("forge.json est déprécié depuis v0.3.0 : les scripts Gradle"
                + " (settings.gradle, build.gradle) sont la source du modèle ;"
                + " forge.json cessera d'être lu à la v0.5.0 — migrez");
        return new LoadedModel(ModelCodec.read(projectRoot), warnings);
    }

    /** Charge depuis les scripts Gradle : cache dérivé d'abord, import ensuite. */
    private static LoadedModel loadFromGradleScripts(Path projectRoot) {
        String clé = cléDeCache(projectRoot);
        Path cache = projectRoot.resolve(".forge").resolve("model")
                .resolve(clé + ".json");
        if (Files.isRegularFile(cache)) {
            try {
                ForgeModel model = ModelCodec.parse(Files.readString(cache));
                List<String> warnings = lireAvertissements(
                        cache.resolveSibling(clé + ".warnings.txt"));
                return strict(projectRoot, new LoadedModel(model, warnings));
            } catch (IOException | ModelException illisible) {
                // Un cache corrompu n'est JAMAIS fatal : on ré-importe.
            }
        }
        List<String> warnings = new ArrayList<>();
        if (Files.isRegularFile(projectRoot.resolve(ModelCodec.MODEL_FILE))) {
            warnings.add("forge.json ignoré : les scripts Gradle sont la"
                    + " source du modèle quand settings.gradle existe");
        }
        ImportGradle.RésultatImport résultat = ImportGradle.importerAverti(projectRoot);
        warnings.addAll(résultat.avertissements());
        LoadedModel loaded = strict(projectRoot,
                new LoadedModel(résultat.modèle(), warnings));
        écrireCache(cache, loaded);
        return loaded;
    }

    /**
     * Le mode strict ({@code forge.strict=true} dans le gradle.properties du
     * projet) : chaque avertissement d'import devient une erreur — citée
     * (fichier:ligne:colonne), jamais générique.
     */
    private static LoadedModel strict(Path projectRoot, LoadedModel loaded) {
        if (!loaded.warnings().isEmpty() && strictDemandé(projectRoot)) {
            throw new ModelException("forge.strict=true : "
                    + loaded.warnings().size() + " avertissement(s) d'import"
                    + " refusé(s) en mode strict — corrigez les scripts (le"
                    + " premier : " + loaded.warnings().get(0) + ")");
        }
        return loaded;
    }

    /** Lit {@code forge.strict} du gradle.properties du projet (faux sinon). */
    private static boolean strictDemandé(Path projectRoot) {
        Path propriétés = projectRoot.resolve("gradle.properties");
        if (!Files.isRegularFile(propriétés)) {
            return false;
        }
        Properties properties = new Properties();
        try {
            try (var lecteur = Files.newBufferedReader(propriétés,
                    StandardCharsets.UTF_8)) {
                properties.load(lecteur);
            }
        } catch (IOException illisible) {
            return false;
        }
        return Boolean.parseBoolean(
                properties.getProperty("forge.strict", "false").trim());
    }

    /**
     * La clé du cache : hachage du CONTENU de toutes les entrées de l'import
     * (scripts settings/build — tous niveaux, gradle.properties,
     * gradle/libs.versions.toml) et de la version du moteur (une autre
     * version du moteur importe autrement : son cache est le sien).
     */
    private static String cléDeCache(Path projectRoot) {
        MessageDigest condensé;
        try {
            condensé = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException algorithmeInconnu) {
            throw new IllegalStateException("SHA-256 absent", algorithmeInconnu);
        }
        condensé.update((EngineVersion.CURRENT + "\n").getBytes(StandardCharsets.UTF_8));
        try (Stream<Path> fichiers = Files.walk(projectRoot, 4)) {
            fichiers.filter(Files::isRegularFile)
                    .filter(ProjectModelLoader::entréeDImport)
                    .sorted()
                    .forEach(fichier -> {
                        condensé.update(fichier.toString()
                                .getBytes(StandardCharsets.UTF_8));
                        try {
                            condensé.update(Files.readAllBytes(fichier));
                        } catch (IOException illisible) {
                            throw new UncheckedIOException(illisible);
                        }
                    });
        } catch (IOException | UncheckedIOException parcours) {
            // Sans parcours, le hachage couvre ce qu'il a pu lire : le pire
            // cas est un cache non réutilisé, jamais un mauvais modèle.
        }
        return HexFormat.of().formatHex(condensé.digest()).substring(0, 32);
    }

    /** Une entrée de l'import : scripts Gradle, propriétés, catalogue. */
    private static boolean entréeDImport(Path fichier) {
        String nom = fichier.getFileName().toString();
        if (nom.equals("gradle.properties")) {
            return true;
        }
        if (nom.equals("libs.versions.toml")
                && fichier.getParent() != null
                && fichier.getParent().getFileName() != null
                && fichier.getParent().getFileName().toString().equals("gradle")) {
            return true;
        }
        return nom.equals("settings.gradle") || nom.equals("settings.gradle.kts")
                || nom.equals("build.gradle") || nom.equals("build.gradle.kts");
    }

    /** Écrit le cache (modèle + avertissements), sans jamais être fatal. */
    private static void écrireCache(Path cache, LoadedModel loaded) {
        try {
            Files.createDirectories(cache.getParent());
            Files.writeString(cache, ModelCodec.write(loaded.model()));
            Files.writeString(cache.resolveSibling(
                            cache.getFileName().toString().replace(".json", ".warnings.txt")),
                    String.join("\n", loaded.warnings()));
        } catch (IOException illisible) {
            // Le cache est jetable : son échec n'est jamais le build.
        }
    }

    /** Lit les avertissements du cache (vide si le fichier manque). */
    private static List<String> lireAvertissements(Path fichier) {
        if (!Files.isRegularFile(fichier)) {
            return List.of();
        }
        try {
            List<String> lignes = Files.readAllLines(fichier, StandardCharsets.UTF_8);
            lignes.removeIf(String::isBlank);
            return lignes;
        } catch (IOException illisible) {
            return List.of();
        }
    }

    /**
     * Le fichier de réglages Gradle du projet, s'il existe.
     *
     * @param projectRoot racine du projet.
     * @return {@code settings.gradle} ou {@code settings.gradle.kts}, sinon null.
     */
    private static Path settingsFile(Path projectRoot) {
        for (String nom : SETTINGS_FILES) {
            Path candidat = projectRoot.resolve(nom);
            if (Files.isRegularFile(candidat)) {
                return candidat;
            }
        }
        return null;
    }
}

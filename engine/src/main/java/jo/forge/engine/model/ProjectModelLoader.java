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
 * devient une DECLINED de build — recommandé en CI. Sans lui, les
 * avertissements partent en WARN sur le canal, après rédaction des
 * secrets.</p>
 */
public final class ProjectModelLoader {

    /** Fichiers de réglages Gradle, par ordre de préférence. */
    private static final String[] SETTINGS_FILES = {"settings.gradle", "settings.gradle.kts"};

    private ProjectModelLoader() {
    }

    /**
     * Un modèle chargé, avec les avertissements et les entrées d'information de
     * sa lecture (constat F1 : rien du rapport d'import n'est jeté).
     *
     * @param model     le modèle validé.
     * @param warnings  les avertissements (source du modèle, constructions
     *                  non reconnues) — éventuellement vide.
     * @param infos     les entrées d'information (constructions neutres hors
     *                  périmètre) — émises au niveau INFO, toujours dans la trace.
     */
    public record LoadedModel(ForgeModel model, List<String> warnings,
                              List<String> infos, String projectName) {

        /** Compatibilité : le modèle sans entrées d'information. */
        public LoadedModel(ForgeModel model, List<String> warnings) {
            this(model, warnings, List.of(), null);
        }

        /** Compatibilité : le modèle sans nom de projet. */
        public LoadedModel(ForgeModel model, List<String> warnings,
                           List<String> infos) {
            this(model, warnings, infos, null);
        }

        /** Fige les listes. */
        public LoadedModel {
            warnings = warnings == null ? List.of() : List.copyOf(warnings);
            infos = infos == null ? List.of() : List.copyOf(infos);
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
        return load(projectRoot, jo.forge.engine.text.Texts.FRENCH);
    }

    /**
     * Charge le modèle du projet dans la LANGUE du build (constat §6 : même
     * l'avertissement de dépréciation de forge.json se compose dans la langue
     * demandée — le golden anglais en contenait une ligne française).
     *
     * @param projectRoot racine du projet (contient forge.json ou les scripts).
     * @param texts       le catalogue de la langue du build.
     * @return le modèle chargé, avec ses avertissements.
     */
    public static LoadedModel load(Path projectRoot, jo.forge.engine.text.Texts texts) {
        if (settingsFile(projectRoot) != null) {
            return loadFromGradleScripts(projectRoot, texts);
        }
        // Repli hérité : forge.json, déprécié depuis v0.3.0 (lot L4) — il
        // cessera d'être lu à la v0.5.0 ; l'avertissement le dit, jamais un
        // silence.
        List<String> warnings = new ArrayList<>();
        warnings.add(texts.forgeJsonDeprecated());
        return new LoadedModel(ModelCodec.read(projectRoot, texts), warnings);
    }

    /** Charge depuis les scripts Gradle : cache dérivé d'abord, import ensuite. */
    private static LoadedModel loadFromGradleScripts(
            Path projectRoot, jo.forge.engine.text.Texts texts) {
        String key = keyOfCache(projectRoot, texts);
        Path cache = projectRoot.resolve(".forge").resolve("model")
                .resolve(key + ".json");
        if (Files.isRegularFile(cache)) {
            try {
                ForgeModel model = ModelCodec.parse(
                        Files.readString(cache), texts);
                List<String> warnings = readWarnings(
                        cache.resolveSibling(key + ".warnings.txt"));
                List<String> infos = readWarnings(
                        cache.resolveSibling(key + ".infos.txt"));
                return strict(projectRoot, new LoadedModel(model, warnings, infos), texts);
            } catch (IOException | ModelException unreadable) {
                // Un cache corrompu n'est JAMAIS fatal : on ré-importe.
            }
        }
        List<String> warnings = new ArrayList<>();
        if (Files.isRegularFile(projectRoot.resolve(ModelCodec.MODEL_FILE))) {
            warnings.add(texts.loaderForgeJsonIgnored());
        }
        ImportGradle.ResultImport result = ImportGradle.importWarned(
                projectRoot, texts);
        warnings.addAll(result.warnings());
        LoadedModel loaded = strict(projectRoot,
                new LoadedModel(result.model(), warnings, result.infos(),
                        result.projectName()), texts);
        writeCache(cache, loaded);
        return loaded;
    }

    /**
     * Le mode strict ({@code forge.strict=true} dans le gradle.properties du
     * projet) : chaque avertissement d'import devient une erreur — citée
     * (fichier:ligne:colonne), jamais générique.
     */
    private static LoadedModel strict(Path projectRoot, LoadedModel loaded,
            jo.forge.engine.text.Texts texts) {
        if (!loaded.warnings().isEmpty() && strictRequested(projectRoot)) {
            throw new ModelException(texts.loaderStrictRefused(
                    loaded.warnings().size(), loaded.warnings().get(0)));
        }
        return loaded;
    }

    /** Lit {@code forge.strict} du gradle.properties du projet (faux sinon). */
    private static boolean strictRequested(Path projectRoot) {
        Path propertiesFile = projectRoot.resolve("gradle.properties");
        if (!Files.isRegularFile(propertiesFile)) {
            return false;
        }
        Properties properties = new Properties();
        try {
            try (var reader = Files.newBufferedReader(propertiesFile,
                    StandardCharsets.UTF_8)) {
                properties.load(reader);
            }
        } catch (IOException unreadable) {
            return false;
        }
        return Boolean.parseBoolean(
                properties.getProperty("forge.strict", "false").trim());
    }

    /**
     * La clé du cache : hachage du CONTENU de toutes les entrées de l'import
     * (scripts settings/build — tous niveaux, gradle.properties,
     * gradle/libs.versions.toml), de la version du moteur (une autre
     * version du moteur importe autrement : son cache est le sien) ET de
     * la LANGUE (suite de D-26 : les avertissements rendus y sont écrits —
     * un build en anglais ne relit pas un cache écrit en français).
     */
    private static String keyOfCache(Path projectRoot,
            jo.forge.engine.text.Texts texts) {
        MessageDigest condensed;
        try {
            condensed = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException algorithmUnknown) {
            throw new IllegalStateException("SHA-256 absent", algorithmUnknown);
        }
        condensed.update((EngineVersion.CURRENT + "\n"
                + texts.code() + "\n").getBytes(StandardCharsets.UTF_8));
        try (Stream<Path> files = Files.walk(projectRoot, 4)) {
            files.filter(Files::isRegularFile)
                    .filter(ProjectModelLoader::enteredOfImport)
                    .sorted()
                    .forEach(file -> {
                        condensed.update(file.toString()
                                .getBytes(StandardCharsets.UTF_8));
                        try {
                            condensed.update(Files.readAllBytes(file));
                        } catch (IOException unreadable) {
                            throw new UncheckedIOException(unreadable);
                        }
                    });
        } catch (IOException | UncheckedIOException walk) {
            // Sans parcours, le hachage couvre ce qu'il a pu lire : le pire
            // cas est un cache non réutilisé, jamais un mauvais modèle.
        }
        return HexFormat.of().formatHex(condensed.digest()).substring(0, 32);
    }

    /** Une entrée de l'import : scripts Gradle, propriétés, catalogue. */
    private static boolean enteredOfImport(Path file) {
        String name = file.getFileName().toString();
        if (name.equals("gradle.properties")) {
            return true;
        }
        if (name.equals("libs.versions.toml")
                && file.getParent() != null
                && file.getParent().getFileName() != null
                && file.getParent().getFileName().toString().equals("gradle")) {
            return true;
        }
        return name.equals("settings.gradle") || name.equals("settings.gradle.kts")
                || name.equals("build.gradle") || name.equals("build.gradle.kts");
    }

    /** Écrit le cache (modèle + avertissements + infos), sans jamais être fatal. */
    private static void writeCache(Path cache, LoadedModel loaded) {
        try {
            Files.createDirectories(cache.getParent());
            Files.writeString(cache, ModelCodec.write(loaded.model()));
            Files.writeString(cache.resolveSibling(
                            cache.getFileName().toString().replace(".json", ".warnings.txt")),
                    String.join("\n", loaded.warnings()));
            Files.writeString(cache.resolveSibling(
                            cache.getFileName().toString().replace(".json", ".infos.txt")),
                    String.join("\n", loaded.infos()));
        } catch (IOException unreadable) {
            // Le cache est jetable : son échec n'est jamais le build.
        }
    }

    /** Lit les avertissements du cache (vide si le fichier manque). */
    private static List<String> readWarnings(Path file) {
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        try {
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            lines.removeIf(String::isBlank);
            return lines;
        } catch (IOException unreadable) {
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
        for (String name : SETTINGS_FILES) {
            Path candidate = projectRoot.resolve(name);
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
        }
        return null;
    }
}

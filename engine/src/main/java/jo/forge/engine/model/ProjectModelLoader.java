package jo.forge.engine.model;

import jo.forge.engine.importgradle.ImportGradle;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Chargeur du modèle d'un projet (lot L0) : LA porte d'entrée du moteur pour
 * lire le modèle — les scripts Gradle s'ils existent, {@code forge.json} en
 * repli.
 *
 * <p>Précédence (rapport §6.5) : un répertoire qui contient
 * {@code settings.gradle} ou {@code settings.gradle.kts} est un projet
 * Gradle — ses scripts sont la source du modèle (décision D-24, import
 * statique : aucun code n'est évalué). S'il contient AUSSI un
 * {@code forge.json}, les scripts gagnent et un avertissement le dit (le
 * fichier dérivé ne doit pas devenir une seconde source de vérité). Sans
 * scripts Gradle, {@code forge.json} reste lu tel quel (repli hérité,
 * période de dépréciation à venir au lot L4).</p>
 *
 * <p>Les avertissements d'import (constructions non comprises, jamais
 * ignorées en silence) remontent à l'appelant : le build les journalise en
 * WARN après rédaction des secrets, la demande de répertoire de tâches les
 * écrit au journal du moteur.</p>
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
     * Charge le modèle d'un projet : scripts Gradle s'ils existent, sinon
     * {@code forge.json}.
     *
     * @param projectRoot racine du projet.
     * @return le modèle et les avertissements de lecture.
     * @throws ModelException si aucune source n'est lisible (ni scripts Gradle,
     *                        ni {@code forge.json}) ou si le contenu est invalide.
     */
    public static LoadedModel load(Path projectRoot) {
        if (settingsFile(projectRoot) != null) {
            List<String> warnings = new ArrayList<>();
            if (Files.isRegularFile(projectRoot.resolve(ModelCodec.MODEL_FILE))) {
                warnings.add("forge.json ignoré : les scripts Gradle sont la "
                        + "source du modèle quand settings.gradle existe");
            }
            ImportGradle.RésultatImport résultat = ImportGradle.importerAverti(projectRoot);
            warnings.addAll(résultat.avertissements());
            return new LoadedModel(résultat.modèle(), warnings);
        }
        return new LoadedModel(ModelCodec.read(projectRoot), List.of());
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

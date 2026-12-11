package jo.forge.engine.importgradle;

import jo.forge.engine.gradle.GradleModelBuilder;
import jo.forge.engine.gradle.ImportReport;
import jo.forge.engine.model.ForgeModel;

import java.nio.file.Path;
import java.util.List;

/**
 * Import STATIQUE de scripts Gradle (Groovy DSL et KTS) vers le modèle déclaratif
 * Forge (décision D-24, étape 13 puis lot L1).
 *
 * <p>Façade : tout le travail vit dans le paquet {@code jo.forge.engine.gradle} —
 * {@link GradleLexer} (jetons localisés ligne:colonne), {@link
 * jo.forge.engine.gradle.GradleScriptParser} (arbre tolérant Block/Call/Assign,
 * les deux DSL), {@link GradleModelBuilder} (modèle + rapport) et
 * {@link ImportReport} (entrées {gravité, fichier, ligne, colonne}). Aucun code
 * Gradle n'est évalué — les constructions non comprises sont signalées,
 * LOCALISÉES, jamais perdues (constats F-1 à F-8 du rapport d'analyse).</p>
 *
 * <p>Reconnu : {@code include} (multi-lignes, modules imbriqués
 * {@code :libs:core}) ; blocs {@code plugins} ({@code id 'x'} ≡
 * {@code id("x")}, {@code kotlin("android")}) ; dépôts {@code google()} /
 * {@code mavenCentral()}, y compris ceux de {@code dependencyResolutionManagement}
 * du settings.gradle (F-4) ; dépendances ({@code 'g:a:v'} ≡ {@code ("g:a:v")},
 * {@code group:/name:/version:}, {@code project(':x')} ≡
 * {@code project(":x")}) ; bloc {@code android} (namespace, defaultConfig,
 * buildFeatures, buildConfigField, manifestPlaceholders, compileOptions, java) ;
 * le langage par plugin Kotlin. Hors périmètre documenté (silencieux) :
 * publishing, tasks.*, configurations, buildTypes/signingConfigs (L3),
 * ext/val (L2). Signalé : dépendances de test (L3), alias et catalogue (L2),
 * BOM, versions interpolées, conditions jamais évaluées.</p>
 */
public final class ImportGradle {

    private ImportGradle() {
    }

    /**
     * Importe un projet Gradle (répertoire contenant {@code settings.gradle}).
     *
     * @param racineGradle racine du projet Gradle.
     * @return le modèle Forge équivalent (validé par le constructeur du modèle).
     * @throws jo.forge.engine.model.ModelException si le projet est illisible
     *         ou incohérent.
     */
    public static ForgeModel importer(Path rootGradle) {
        return importWarned(rootGradle).model();
    }

    /**
     * Importe en retournant aussi les avertissements et les entrées d'information
     * (constructions non reconnues ou hors périmètre, rendus localisés
     * {@code fichier:ligne:colonne — message}) — RIEN du rapport n'est jeté
     * (constat F1 : les entrées INFO partent au niveau INFO du build).
     *
     * @param racineGradle racine du projet Gradle.
     * @return le modèle, les avertissements et les entrées d'information.
     */
    public static ResultImport importWarned(Path rootGradle) {
        return importWarned(rootGradle,
                jo.forge.engine.text.Texts.FRENCH);
    }

    /**
     * Importe DANS LA LANGUE du build (suite de D-26) : avertissements,
     * entrées d'information et exceptions de l'import se composent dans
     * le catalogue donné.
     *
     * @param racineGradle racine du projet Gradle.
     * @param texts        le catalogue de la langue du build.
     * @return le modèle, les avertissements et les entrées d'information.
     */
    public static ResultImport importWarned(Path rootGradle,
            jo.forge.engine.text.Texts texts) {
        GradleModelBuilder builder = GradleModelBuilder.on(rootGradle, texts);
        ForgeModel model = builder.build();
        return new ResultImport(model, builder.report().warnings(),
                builder.report().infos(), builder.projectName());
    }

    /**
     * Résultat d'un import avec avertissements, entrées d'information
     * localisés et le NOM DU PROJET lu de {@code rootProject.name}
     * (D-44 — null si absent).
     */
    public record ResultImport(ForgeModel model, List<String> warnings,
                               List<String> infos, String projectName) {

        /** Compatibilité : le résultat sans nom de projet. */
        public ResultImport(ForgeModel model, List<String> warnings,
                            List<String> infos) {
            this(model, warnings, infos, null);
        }

        /** Compatibilité : le résultat sans entrées d'information. */
        public ResultImport(ForgeModel model, List<String> warnings) {
            this(model, warnings, List.of());
        }
    }
}

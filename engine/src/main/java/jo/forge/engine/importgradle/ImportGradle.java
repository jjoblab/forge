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
    public static ForgeModel importer(Path racineGradle) {
        return importerAverti(racineGradle).modèle();
    }

    /**
     * Importe en retournant aussi les avertissements (constructions non
     * reconnues, rendus localisés {@code fichier:ligne:colonne — message}).
     *
     * @param racineGradle racine du projet Gradle.
     * @return le modèle et les avertissements.
     */
    public static RésultatImport importerAverti(Path racineGradle) {
        GradleModelBuilder builder = GradleModelBuilder.on(racineGradle);
        ForgeModel model = builder.build();
        return new RésultatImport(model, builder.report().warnings());
    }

    /** Résultat d'un import avec avertissements localisés. */
    public record RésultatImport(ForgeModel modèle, List<String> avertissements) {
    }
}

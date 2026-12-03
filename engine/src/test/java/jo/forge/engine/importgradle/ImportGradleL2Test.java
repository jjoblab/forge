package jo.forge.engine.importgradle;

import jo.forge.engine.model.ForgeModule;
import jo.forge.engine.model.ModuleDependency;
import jo.forge.engine.model.ModuleType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests du lot L2 : les valeurs interpolées se résolvent (gradle.properties,
 * ext, val/def) et le catalogue de versions sert les alias libs.* — une valeur
 * manquante est signalée localisée, jamais une perte silencieuse (rapport §6.4).
 */
class ImportGradleL2Test {

    @TempDir
    Path temporaire;

    /**
     * Le catalogue de versions : {@code implementation libs.okhttp} et
     * {@code alias(libs.plugins.android.application)} se résolvent — le
     * critère d'acceptation 6.7.2 (quatre dépendances) devient atteignable.
     */
    @Test
    void catalogueDeVersionsEtAlias() throws IOException {
        écrire("settings.gradle", "include ':app'\n");
        écrire("gradle/libs.versions.toml", String.join("\n",
                "[versions]",
                "okhttp = \"4.12.0\"",
                "agp = \"8.5.2\"",
                "",
                "[libraries]",
                "okhttp = { module = \"com.squareup.okhttp3:okhttp\", version.ref = \"okhttp\" }",
                "androidx-core = { group = \"androidx.core\", name = \"core\", version = \"1.12.0\" }",
                "autre = \"com.exemple:autre:2.0\"",
                "",
                "[plugins]",
                "android-application = { id = \"com.android.application\", version.ref = \"agp\" }",
                ""));
        écrire("app/build.gradle", String.join("\n",
                "plugins {",
                "    alias(libs.plugins.android.application)",
                "}",
                "android {",
                "    namespace 'demo.app'",
                "}",
                "dependencies {",
                "    implementation libs.okhttp",
                "    implementation(libs.androidx.core)",
                "    implementation libs.autre",
                "}",
                ""));

        ImportGradle.RésultatImport résultat = ImportGradle.importerAverti(temporaire);
        assertTrue(résultat.avertissements().isEmpty(),
                "trois formes d'alias, aucune non comprise : "
                        + résultat.avertissements());
        ForgeModule app = résultat.modèle().module("app").orElseThrow();
        assertEquals(ModuleType.APPLICATION, app.type(),
                "alias(libs.plugins.android.application) résout le plugin Android");
        assertEquals("demo.app", app.android().orElseThrow().namespace());
        assertEquals(3, app.dependencies().size(),
                "les trois dépendances par alias sont importées");
        assertTrue(app.dependencies().stream()
                        .anyMatch(d -> d instanceof ModuleDependency.MavenDependency m
                                && "com.squareup.okhttp3".equals(m.group())
                                && "4.12.0".equals(m.version())),
                "version.ref du catalogue est résolue : " + app.dependencies());
        assertTrue(app.dependencies().stream()
                        .anyMatch(d -> d instanceof ModuleDependency.MavenDependency m
                                && "androidx.core".equals(m.group())
                                && "1.12.0".equals(m.version())),
                "group/name/version du catalogue : " + app.dependencies());
    }

    /**
     * Un alias inconnu du catalogue : signalé localisé (fichier:ligne:colonne),
     * jamais silencieux.
     */
    @Test
    void aliasInconnuSignaléLocalisé() throws IOException {
        écrire("settings.gradle", "include ':app'\n");
        écrire("app/build.gradle", String.join("\n",
                "plugins { id 'java-library' }",
                "dependencies {",
                "    implementation libs.inconnu",
                "}",
                ""));
        ImportGradle.RésultatImport résultat = ImportGradle.importerAverti(temporaire);
        assertTrue(résultat.avertissements().stream()
                        .anyMatch(a -> a.startsWith("app/build.gradle:3:5")
                                && (a.contains("alias de catalogue inconnu")
                                || a.contains("catalogue non résolue"))),
                "l'alias inconnu est signalé avec sa position : "
                        + résultat.avertissements());
        assertTrue(résultat.modèle().module("app").orElseThrow()
                .dependencies().isEmpty());
    }

    /**
     * Les valeurs interpolées se résolvent : gradle.properties, ext { },
     * val/def — la dépendance arrive PROPRE, sans avertissement.
     */
    @Test
    void interpolationsRésoluesSansAvertissement() throws IOException {
        écrire("settings.gradle", "include ':app'\n");
        écrire("gradle.properties", String.join("\n",
                "# Propriétés du projet.",
                "okhttpVersion=4.12.0",
                ""));
        écrire("app/build.gradle", String.join("\n",
                "plugins { id 'java-library' }",
                "ext {",
                "    coreVersion = '1.12.0'",
                "}",
                "val outillage = \"2.1.0\"",
                "dependencies {",
                "    implementation \"com.squareup.okhttp3:okhttp:${okhttpVersion}\"",
                "    implementation \"androidx.core:core:$coreVersion\"",
                "    implementation \"com.exemple:outillage:${outillage}\"",
                "}",
                ""));

        ImportGradle.RésultatImport résultat = ImportGradle.importerAverti(temporaire);
        assertTrue(résultat.avertissements().isEmpty(),
                "les trois sources de valeurs résolvent sans bruit : "
                        + résultat.avertissements());
        ForgeModule app = résultat.modèle().module("app").orElseThrow();
        assertEquals(3, app.dependencies().size());
        assertTrue(app.dependencies().stream()
                        .anyMatch(d -> d instanceof ModuleDependency.MavenDependency m
                                && "4.12.0".equals(m.version())),
                "${okhttpVersion} résolu depuis gradle.properties");
        assertTrue(app.dependencies().stream()
                        .anyMatch(d -> d instanceof ModuleDependency.MavenDependency m
                                && "1.12.0".equals(m.version())),
                "$coreVersion résolu depuis ext { }");
        assertTrue(app.dependencies().stream()
                        .anyMatch(d -> d instanceof ModuleDependency.MavenDependency m
                                && "2.1.0".equals(m.version())),
                "${outillage} résolu depuis val");
    }

    /**
     * Une valeur manquante : la dépendance reste avec sa coordonnée BRUTE et
     * un avertissement LOCALISÉ — jamais une perte silencieuse (critère 6.7.4).
     */
    @Test
    void valeurManquanteGardéeEtSignalée() throws IOException {
        écrire("settings.gradle", "include ':app'\n");
        écrire("app/build.gradle", String.join("\n",
                "plugins { id 'java-library' }",
                "dependencies {",
                "    implementation \"com.exemple:outils:${inconnue}\"",
                "}",
                ""));
        ImportGradle.RésultatImport résultat = ImportGradle.importerAverti(temporaire);
        assertTrue(résultat.avertissements().stream()
                        .anyMatch(a -> a.startsWith("app/build.gradle:3:5")
                                && a.contains("version interpolée non résolue")),
                "la valeur manquante est signalée localisée : "
                        + résultat.avertissements());
        ForgeModule app = résultat.modèle().module("app").orElseThrow();
        assertEquals(1, app.dependencies().size(),
                "la dépendance reste, coordonnée brute comprise");
        assertEquals("${inconnue}",
                ((ModuleDependency.MavenDependency) app.dependencies().get(0)).version());
    }

    /**
     * versionCode/versionName par propriété (le dépôt Forge l'écrit :
     * {@code versionCode forgeVersionCode as Integer}).
     */
    @Test
    void versionCodeEtNomParPropriété() throws IOException {
        écrire("settings.gradle", "include ':app'\n");
        écrire("gradle.properties", String.join("\n",
                "forgeVersion=0.3.0",
                "forgeVersionCode=42",
                ""));
        écrire("app/build.gradle", String.join("\n",
                "plugins { id 'com.android.application' }",
                "android {",
                "    namespace 'demo.app'",
                "    defaultConfig {",
                "        versionCode forgeVersionCode as Integer",
                "        versionName forgeVersion",
                "    }",
                "}",
                ""));
        ImportGradle.RésultatImport résultat = ImportGradle.importerAverti(temporaire);
        assertTrue(résultat.avertissements().isEmpty(),
                "aucun bruit : " + résultat.avertissements());
        var facette = résultat.modèle().module("app").orElseThrow()
                .android().orElseThrow();
        assertEquals(42, facette.versionCode(),
                "versionCode résolu depuis gradle.properties");
        assertEquals("0.3.0", facette.versionName(),
                "versionName résolu depuis gradle.properties");
    }

    private void écrire(String chemin, String contenu) throws IOException {
        Path fichier = temporaire.resolve(chemin);
        if (fichier.getParent() != null) {
            Files.createDirectories(fichier.getParent());
        }
        Files.writeString(fichier, contenu);
    }
}

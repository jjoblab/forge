package jo.forge.engine.server;

import jo.forge.api.WorkspaceAnalyzeKotlin;
import jo.forge.api.WorkspaceAndroidData;
import jo.forge.api.WorkspaceAar;
import jo.forge.api.WorkspaceBuildConfigField;
import jo.forge.api.WorkspaceClasspathEntry;
import jo.forge.api.WorkspaceClasspaths;
import jo.forge.api.WorkspaceClasspathRequest;
import jo.forge.api.WorkspaceDiagnostic;
import jo.forge.api.WorkspaceKotlinAnalysis;
import jo.forge.api.WorkspaceModel;
import jo.forge.api.WorkspaceModule;
import jo.forge.api.WorkspacePrepared;
import jo.forge.api.WorkspacePreparedModule;
import jo.forge.api.WorkspaceResValue;
import jo.forge.engine.text.Texts;
import jo.forge.json.Json;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Le CONTRAT de données de l'espace de travail (chantier 8, lot 1 du plan
 * d'espace de travail, code-lsp historique) : les fichiers JSON d'exemple VERSIONNÉS sous
 * {@code src/test/resources/contract/workspace/} — le dépôt IDE consommateur (code-lsp historique) les
 * rejoue de son côté (désérialisation), et ce test régénère et compare :
 * une dérive du contrat (un champ renommé, une sémantique changée) fait
 * ÉCHOUER les deux côtés, jamais un pont silencieusement cassé.
 *
 * <p>Les chemins sont NORMALISÉS (la racine du projet devient
 * {@code <projet>}) : les fichiers d'or sont portables d'une machine à
 * l'autre. Les champs VOLATILS (durées, nombres recompilés) sont figés à
 * zéro : le contrat porte la FORME et le FOND, jamais la mesure.</p>
 */
class WorkspaceContractTest {

    /** La racine du dépôt (les exemples et les fichiers d'or y vivent). */
    private static final Path ROOT_REPOSITORY = Path.of("..");

    /** Le dossier des fichiers d'or du contrat. */
    private static final Path CONTRACT = ROOT_REPOSITORY
            .resolve("engine/src/test/resources/contract/workspace");

    @TempDir
    Path temporary;

    @Test
    @Timeout(900)
    void contractOfKotlinHilt() throws Exception {
        Path root = example("kotlin-hilt");
        WorkspaceService service = new WorkspaceService(null, null);

        // La préparation d'abord (le flot du pont : prepare puis lectures).
        WorkspacePrepared prepared = service.prepare(root, "", Texts.FRENCH,
                System.err);
        assertTrue(prepared.success(), "la préparation réussit : "
                + prepared.failures());

        WorkspaceModel model = service.open(root, Texts.FRENCH);
        WorkspaceClasspaths classpath = service.classpath(root, "app",
                WorkspaceClasspathRequest.SCOPE_COMPILE, Texts.FRENCH);
        WorkspaceAndroidData android = service.android(root, "app",
                Texts.FRENCH);

        // L'analyse avec un contenu NON ENREGISTRÉ erroné : le contrat le
        // documente (le pont s'y abonne, la version du document revient).
        Path source = root.resolve("app/src/main/kotlin/demo/app/MainActivity.kt");
        Assumptions.assumeTrue(Files.isRegularFile(source),
                "source de l'exemple introuvable : " + source);
        String broken = Files.readString(source)
                .replace("import android.os.Bundle", "import android.os.Zzzzzz");
        WorkspaceKotlinAnalysis analysis = jo.forge.engine.pipeline.java
                .KotlinAnalysis.analyze(
                        jo.forge.engine.model.ProjectModelLoader.load(root,
                                Texts.FRENCH).model(), root, null, null,
                        new WorkspaceAnalyzeKotlin(root.toString(), "app", 42L,
                                List.of(), List.of(),
                                List.of(new WorkspaceAnalyzeKotlin.UnsavedContent(
                                        source.toString(), broken))),
                        Texts.FRENCH);
        assertTrue(analysis.available(), "l'analyse tient");

        // Les fichiers d'or : un par réponse du contrat.
        compare("modele-kotlin-hilt.json", jsonOfModel(model, root));
        compare("classpath-compile-kotlin-hilt.json",
                jsonOfClasspath(classpath, root));
        compare("android-kotlin-hilt.json", jsonOfAndroid(android, root));
        compare("prepare-kotlin-hilt.json", jsonOfPrepared(prepared, root));
        compare("analyse-kotlin-hilt.json", jsonOfAnalysis(analysis, root));
    }

    // ---- Le rendu JSON du contrat (chemins normalisés, mesures figées) ----

    private Map<String, Object> jsonOfModel(WorkspaceModel model, Path root) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("projectRoot", "<projet>");
        map.put("kotlinCompilerAvailable", model.kotlinCompilerAvailable());
        List<Object> modules = new ArrayList<>();
        for (WorkspaceModule module : model.modules()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", module.name());
            m.put("type", module.type());
            m.put("language", module.language());
            m.put("javaRelease", module.javaRelease());
            m.put("sourceRoots", normalized(module.sourceRoots(), root));
            m.put("generatedRoots", normalized(module.generatedRoots(), root));
            m.put("testSourceRoots", normalized(module.testSourceRoots(), root));
            m.put("resourceRoots", normalized(module.resourceRoots(), root));
            m.put("moduleDependencies", module.moduleDependencies());
            m.put("android", module.android());
            m.put("composeActive", module.composeActive());
            m.put("compilerPlugins", module.compilerPlugins());
            modules.add(m);
        }
        map.put("modules", modules);
        map.put("importGaps", model.importGaps());
        return map;
    }

    private Map<String, Object> jsonOfClasspath(WorkspaceClasspaths classpath,
                                                Path root) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("module", classpath.module());
        map.put("scope", classpath.scope());
        map.put("resolved", classpath.resolved());
        List<Object> entries = new ArrayList<>();
        for (WorkspaceClasspathEntry entry : classpath.entries()) {
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("coordinate", entry.coordinate());
            e.put("path", normalized(entry.path(), root));
            e.put("sha256", entry.sha256());
            e.put("packaging", entry.packaging());
            e.put("explodedDirectory", entry.explodedDirectory() == null ? null
                    : normalized(entry.explodedDirectory(), root));
            entries.add(e);
        }
        map.put("entries", entries);
        return map;
    }

    private Map<String, Object> jsonOfAndroid(WorkspaceAndroidData data, Path root) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("module", data.module());
        map.put("namespace", data.namespace());
        map.put("applicationId", data.applicationId());
        map.put("minSdk", data.minSdk());
        map.put("targetSdk", data.targetSdk());
        map.put("compileSdk", data.compileSdk());
        map.put("resourceDirs", normalized(data.resourceDirs(), root));
        map.put("manifest", normalized(data.manifest(), root));
        map.put("viewBinding", data.viewBinding());
        map.put("dataBinding", data.dataBinding());
        map.put("buildConfig", data.buildConfig());
        map.put("nonTransitiveRClass", data.nonTransitiveRClass());
        map.put("nonFinalResIds", data.nonFinalResIds());
        List<Object> resValues = new ArrayList<>();
        for (WorkspaceResValue resValue : data.resValues()) {
            resValues.add(Map.of("type", resValue.type(), "name", resValue.name(),
                    "value", resValue.value()));
        }
        map.put("resValues", resValues);
        List<Object> fields = new ArrayList<>();
        for (WorkspaceBuildConfigField field : data.buildConfigFields()) {
            fields.add(Map.of("type", field.type(), "name", field.name(),
                    "value", field.value()));
        }
        map.put("buildConfigFields", fields);
        map.put("androidJar", "<sdk>/android.jar");
        List<Object> aars = new ArrayList<>();
        for (WorkspaceAar aar : data.aars()) {
            Map<String, Object> a = new LinkedHashMap<>();
            a.put("coordinate", aar.coordinate());
            a.put("directory", normalized(aar.directory(), root));
            a.put("manifest", normalized(aar.manifest(), root));
            a.put("resDirectory", normalized(aar.resDirectory(), root));
            a.put("rTxt", normalized(aar.rTxt(), root));
            aars.add(a);
        }
        map.put("aars", aars);
        return map;
    }

    private Map<String, Object> jsonOfPrepared(WorkspacePrepared prepared,
                                               Path root) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("success", prepared.success());
        map.put("failures", prepared.failures());
        map.put("durationMs", 0);
        List<Object> modules = new ArrayList<>();
        for (WorkspacePreparedModule module : prepared.prepared()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("module", module.module());
            m.put("buildConfig", normalized(module.buildConfig(), root));
            m.put("viewBinding", normalized(module.viewBinding(), root));
            m.put("ksp", normalized(module.ksp(), root));
            m.put("hilt", normalized(module.hilt(), root));
            modules.add(m);
        }
        map.put("prepared", modules);
        return map;
    }

    private Map<String, Object> jsonOfAnalysis(WorkspaceKotlinAnalysis analysis,
                                               Path root) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("module", analysis.module());
        map.put("documentVersion", analysis.documentVersion());
        map.put("durationMs", 0);
        map.put("recompiledFiles", 0);
        map.put("warm", analysis.warm());
        map.put("available", analysis.available());
        List<Object> diagnostics = new ArrayList<>();
        for (WorkspaceDiagnostic diagnostic : analysis.diagnostics()) {
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("severity", diagnostic.severity());
            d.put("file", normalized(diagnostic.file(), root));
            d.put("line", diagnostic.line());
            d.put("column", diagnostic.column());
            d.put("code", diagnostic.code());
            d.put("message", diagnostic.message());
            d.put("tool", diagnostic.tool());
            diagnostics.add(d);
        }
        map.put("diagnostics", diagnostics);
        return map;
    }

    /** Normalise un chemin : la racine du projet devient {@code <projet>}. */
    private static String normalized(String path, Path root) {
        if (path == null || path.isBlank()) {
            return path;
        }
        return path.replace(root.toString(), "<projet>");
    }

    private static List<String> normalized(List<String> paths, Path root) {
        List<String> normalized = new ArrayList<>(paths.size());
        for (String path : paths) {
            normalized.add(normalized(path, root));
        }
        return normalized;
    }

    /** Compare le rendu au fichier d'or (absent : il s'ÉCRIT, à relire). */
    private void compare(String name, Map<String, Object> rendered)
            throws IOException {
        String json = Json.write(rendered);
        Path golden = CONTRACT.resolve(name);
        if (!Files.isRegularFile(golden)) {
            Files.createDirectories(golden.getParent());
            Files.writeString(golden, json);
            org.junit.jupiter.api.Assertions.fail("fichier d'or ÉCRIT (relire le "
                    + "diff avant de le committer) : " + golden);
        }
        assertEquals(Files.readString(golden), json,
                "le contrat a dérivé : " + name + " — relire le diff, le " +
                        "dépôt IDE consommateur rejoue ce fichier");
    }

    /** Copie un exemple du dépôt vers le temporaire, retourne sa racine. */
    private Path example(String name) throws IOException {
        Path source = ROOT_REPOSITORY.resolve("examples").resolve(name)
                .toAbsolutePath().normalize();
        Assumptions.assumeTrue(Files.isDirectory(source),
                "exemple introuvable : " + source);
        Path root = temporary.resolve(name);
        try (var walk = Files.walk(source)) {
            walk.filter(Files::isRegularFile).forEach(file -> {
                try {
                    Path target = root.resolve(source.relativize(file).toString());
                    Files.createDirectories(target.getParent());
                    Files.copy(file, target,
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException failure) {
                    throw new java.io.UncheckedIOException(failure);
                }
            });
        }
        return root;
    }
}

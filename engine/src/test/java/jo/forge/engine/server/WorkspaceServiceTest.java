package jo.forge.engine.server;

import jo.forge.api.WorkspaceAnalyzeKotlin;
import jo.forge.api.WorkspaceAndroidData;
import jo.forge.api.WorkspaceClasspathEntry;
import jo.forge.api.WorkspaceClasspaths;
import jo.forge.api.WorkspaceDiagnostic;
import jo.forge.api.WorkspaceKotlinAnalysis;
import jo.forge.api.WorkspaceModel;
import jo.forge.api.WorkspaceModule;
import jo.forge.api.WorkspacePrepared;
import jo.forge.api.WorkspacePreparedModule;
import jo.forge.engine.text.Texts;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Le service de l'espace de travail (chantier 8.1) sur les VRAIS exemples du
 * dépôt — les critères d'acceptation de la feuille de route :
 *
 * <ul>
 *   <li>{@code workspace/prepare} sur {@code application-compose} et
 *       {@code kotlin-hilt} : toutes les racines générées EXISTENT et sont
 *       listées (BuildConfig, ViewBinding, KSP, {@code Hilt_*}) ;</li>
 *   <li>le classpath ordonné avec sha256, les AAR explosés (R.txt compris) ;</li>
 *   <li>les données Android champ pour champ celles de
 *       {@code ContractAndroidEngine} ;</li>
 *   <li>{@code analyzeKotlin} : les diagnostics K2 sur une modification, avec
 *       la version du document (chantier 8.4).</li>
 * </ul>
 */
class WorkspaceServiceTest {

    /** La racine du dépôt (les exemples y vivent). */
    private static final Path ROOT_REPOSITORY = Path.of("..");

    @TempDir
    Path temporary;

    /** Le service testé (machine de développement : pas de moteur installé). */
    private WorkspaceService service() {
        return new WorkspaceService(null, null);
    }

    @Test
    @Timeout(900)
    void prepareOnKotlinHiltListsGeneratedRoots() throws Exception {
        Path root = example("kotlin-hilt");
        WorkspacePrepared prepared = service().prepare(root, "", Texts.FRENCH,
                System.err);
        assertTrue(prepared.success(), "la préparation réussit : "
                + prepared.failures());
        assertEquals(List.of("di", "app"),
                prepared.prepared().stream()
                        .map(WorkspacePreparedModule::module).toList(),
                "les DEUX modules sont préparés");
        Optional<WorkspacePreparedModule> app = prepared.prepared().stream()
                .filter(module -> module.module().equals("app")).findFirst();
        assertTrue(app.isPresent());
        // Le critère d'acceptation : les racines générées EXISTENT et sont
        // listées — KSP porte les sources Hilt_* (Hilt_App, Hilt_MainActivity).
        assertTrue(app.get().roots().stream()
                        .anyMatch(generated -> Files.isDirectory(Path.of(generated))),
                "au moins une racine générée existe : " + app.get().roots());
        assertTrue(Files.isDirectory(Path.of(app.get().ksp())),
                "la racine KSP existe : " + app.get().ksp());
        // Les bases Hilt_ sont générées en source JAVA (hilt code en javapoet
        // même pour un module Kotlin — mesuré par le banc d'exemples).
        assertTrue(Files.isRegularFile(Path.of(app.get().ksp())
                        .resolve("java").resolve("demo").resolve("app")
                        .resolve("Hilt_App.java")),
                "la base Hilt_App est générée dans la racine KSP : "
                        + app.get().ksp());
    }

    @Test
    @Timeout(900)
    void prepareOnApplicationComposeSucceeds() throws Exception {
        Path root = example("application-compose");
        WorkspacePrepared prepared = service().prepare(root, "", Texts.FRENCH,
                System.err);
        assertTrue(prepared.success(), "la préparation réussit : "
                + prepared.failures());
        assertEquals(1, prepared.prepared().size(), "un seul module (app)");
        assertEquals("app", prepared.prepared().get(0).module());
    }

    @Test
    @Timeout(900)
    void classpathAfterPrepareIsOrderedWithShaAndExplodedAars() throws Exception {
        Path root = example("kotlin-hilt");
        WorkspaceService service = service();
        service.prepare(root, "", Texts.FRENCH, System.err);
        WorkspaceClasspaths classpath = service.classpath(root, "app",
                jo.forge.api.WorkspaceClasspathRequest.SCOPE_COMPILE, Texts.FRENCH);
        assertTrue(classpath.resolved(), "la résolution a tourné");
        assertFalse(classpath.entries().isEmpty(), "le classpath n'est pas vide");
        for (WorkspaceClasspathEntry entry : classpath.entries()) {
            assertFalse(entry.sha256().isBlank(),
                    "chaque entrée porte son sha256 : " + entry.coordinate());
            assertTrue(Files.isRegularFile(Path.of(entry.path())),
                    "le jar existe : " + entry.path());
        }
        // hilt-android est un AAR : explosé, avec son R.txt (le format v4
        // d'explosion l'extrait — le contrat de l'espace de travail le sert).
        List<WorkspaceClasspathEntry> aars = classpath.entries().stream()
                .filter(WorkspaceClasspathEntry::aar).toList();
        assertFalse(aars.isEmpty(), "le classpath porte des AAR");
        boolean aarAvecRTxt = false;
        for (WorkspaceClasspathEntry aar : aars) {
            if (Files.isRegularFile(Path.of(aar.explodedDirectory())
                    .resolve("R.txt"))) {
                aarAvecRTxt = true;
            }
            assertTrue(Files.isDirectory(Path.of(aar.explodedDirectory())),
                    "l'AAR est explosé : " + aar.coordinate());
        }
        assertTrue(aarAvecRTxt, "au moins un AAR porte son R.txt (explosion v4)");
    }

    @Test
    @Timeout(900)
    void androidDataCarriesContractAndroidEngineFields() throws Exception {
        Path root = example("kotlin-hilt");
        WorkspaceService service = service();
        // Les AAR explosés viennent de la résolution : la préparation d'abord
        // (le flot du pont — prepare puis lectures).
        service.prepare(root, "", Texts.FRENCH, System.err);
        WorkspaceAndroidData data = service.android(root, "app", Texts.FRENCH);
        // Champ pour champ ContractAndroidEngine (le pont recopie sans
        // adapter — tout écart serait un bug du contrat).
        assertEquals("demo.app", data.namespace());
        assertEquals("demo.app", data.applicationId());
        assertEquals(28, data.minSdk());
        assertEquals(34, data.targetSdk());
        assertEquals(34, data.compileSdk());
        assertFalse(data.resourceDirs().isEmpty(), "les dossiers res sont listés");
        assertTrue(data.resourceDirs().get(0).endsWith("app/src/main/res"));
        assertTrue(data.manifest().endsWith("app/src/main/AndroidManifest.xml"));
        assertFalse(data.viewBinding(), "ViewBinding non demandé");
        assertFalse(data.dataBinding(), "DataBinding JAMAIS pris en charge");
        assertFalse(data.buildConfig(), "BuildConfig non demandé");
        assertTrue(data.nonTransitiveRClass(), "défaut AGP 8 : R non transitive");
        assertTrue(data.nonFinalResIds(), "défaut AGP 8 : identifiants non finaux");
        assertTrue(Files.isRegularFile(Path.of(data.manifest())),
                "le manifeste existe");
        assertFalse(data.androidJar().isBlank(),
                "android.jar résolu : " + data.androidJar());
        assertTrue(Files.isRegularFile(Path.of(data.androidJar())),
                "android.jar existe");
        assertFalse(data.aars().isEmpty(), "les AAR du classpath sont listés");
        assertTrue(data.aars().stream().anyMatch(aar ->
                        aar.coordinate().startsWith("com.google.dagger:hilt-android")),
                "hilt-android y est : " + data.aars());
    }

    @Test
    @Timeout(900)
    void openServesTheModelSeenByTheEditor() throws Exception {
        Path root = example("kotlin-hilt");
        WorkspaceModel model = service().open(root, Texts.FRENCH);
        assertEquals(root.toString(), model.projectRoot());
        assertEquals(2, model.modules().size(), "di et app");
        Optional<WorkspaceModule> app = model.modules().stream()
                .filter(module -> module.name().equals("app")).findFirst();
        assertTrue(app.isPresent());
        assertTrue(app.get().android(), "app porte une facette Android");
        assertEquals("kotlin", app.get().language());
        assertEquals(17, app.get().javaRelease());
        assertEquals(List.of("di"), app.get().moduleDependencies(),
                "les frères dont app dépend");
        assertFalse(app.get().sourceRoots().isEmpty(), "les racines sources existent");
        assertTrue(app.get().sourceRoots().get(0).contains("src"),
                "une racine source du module : " + app.get().sourceRoots());
        assertTrue(model.kotlinCompilerAvailable(),
                "le compilateur Kotlin est présent (JVM de test)");
    }

    @Test
    @Timeout(900)
    void analyzeKotlinReturnsDiagnosticsWithDocumentVersion() throws Exception {
        Path root = example("kotlin-hilt");
        WorkspaceService service = service();
        // L'analyse exige les classes des frères et le classpath : la
        // préparation d'abord (le flot du pont — prepare puis analyze).
        service.prepare(root, "", Texts.FRENCH, System.err);
        Path source = root.resolve("app/src/main/kotlin/demo/app/MainActivity.kt");
        Assumptions.assumeTrue(Files.isRegularFile(source),
                "source de l'exemple introuvable : " + source);

        // Premier passage : les sources TELLES QUELLES — l'initialisation.
        WorkspaceKotlinAnalysis first = analyze(service, root, source, null, 1L);
        assertNotNull(first);
        assertTrue(first.available(), "le chemin d'analyse tient : "
                + first.diagnostics());
        assertTrue(first.diagnostics().stream().noneMatch(diagnostic ->
                        "ERROR".equals(diagnostic.severity())),
                "les sources propres n'ont pas d'erreur : " + first.diagnostics());
        assertEquals(1L, first.documentVersion(),
                "la version du document revient telle quelle");

        // Le contenu NON ENREGISTRÉ avec une erreur : l'analyse voit ce que
        // l'éditeur AFFICHE (un calque), le diagnostic porte le chemin RÉEL.
        String broken = Files.readString(source)
                .replace("import android.os.Bundle", "import android.os.Zzzzzz");
        WorkspaceKotlinAnalysis second = analyze(service, root, source, broken, 2L);
        assertTrue(second.available());
        assertEquals(2L, second.documentVersion(), "la version ANALYSÉE revient");
        assertTrue(second.diagnostics().stream().anyMatch(diagnostic ->
                        "ERROR".equals(diagnostic.severity())
                                && diagnostic.file().equals(source.toString())),
                "l'erreur non enregistrée est vue sur le fichier RÉEL : "
                        + second.diagnostics());
        assertTrue(second.diagnostics().stream().anyMatch(diagnostic ->
                        diagnostic.message().contains("Zzzzzz")),
                "le message cite le symbole inconnu : " + second.diagnostics());

        // Le fichier sur disque est INTACT — l'analyse ne touche JAMAIS les
        // sources de l'utilisateur (le calque seul a vu le contenu).
        assertTrue(Files.readString(source).contains("import android.os.Bundle"),
                "la source réelle est intacte");
    }

    @Test
    @Timeout(120)
    void unknownModuleIsRefusedHonestly() throws Exception {
        Path root = example("kotlin-hilt");
        try {
            service().classpath(root, "module-qui-n-existe-pas",
                    jo.forge.api.WorkspaceClasspathRequest.SCOPE_COMPILE,
                    Texts.FRENCH);
            org.junit.jupiter.api.Assertions.fail("le module inconnu est refusé");
        } catch (jo.forge.engine.model.ModelException expected) {
            assertTrue(expected.getMessage().contains("module-qui-n-existe-pas"),
                    "le message cite le module : " + expected.getMessage());
        }
    }

    /** Une requête d'analyse (contenu non enregistré ou null). */
    private WorkspaceKotlinAnalysis analyze(WorkspaceService service, Path root,
                                            Path file, String unsaved,
                                            long version) {
        List<WorkspaceAnalyzeKotlin.UnsavedContent> contents = unsaved == null
                ? List.of()
                : List.of(new WorkspaceAnalyzeKotlin.UnsavedContent(
                        file.toString(), unsaved));
        WorkspaceAnalyzeKotlin request = new WorkspaceAnalyzeKotlin(root.toString(),
                "app", version, List.of(), List.of(), contents);
        return jo.forge.engine.pipeline.java.KotlinAnalysis.analyze(
                jo.forge.engine.model.ProjectModelLoader.load(root,
                        Texts.FRENCH).model(), root, null, null, request,
                Texts.FRENCH);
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

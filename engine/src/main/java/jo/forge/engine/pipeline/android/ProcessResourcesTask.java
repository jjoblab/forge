package jo.forge.engine.pipeline.android;

import jo.forge.engine.model.ForgeModule;
import jo.forge.engine.pipeline.ProjectLayout;
import jo.forge.engine.pipeline.java.ClasspathFile;
import jo.forge.engine.tasks.Task;
import jo.forge.engine.tasks.TaskContext;
import jo.forge.engine.tasks.TaskIO;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Tâche {@code <module>:processResources} : compile les ressources Android par
 * {@code aapt2 compile}, puis lie le tout ({@code aapt2 link}) avec le manifeste et la
 * plate-forme — produit l'APK de base (ressources + manifeste) et les sources R du
 * module.
 *
 * <p>Granularité v1 : la tâche est l'unité d'incrémentalité (une ressource modifiée
 * re-compile le répertoire concerné et relance la liaison) — l'empreinte par contenu
 * évite tout travail quand rien ne change. La compilation incrémentale PAR FICHIER
 * (index source→sortie) reste l'amélioration A-9, non livrée (consignée).</p>
 *
 * <p><b>Ressources des AAR</b> (v0.2.15, Compose) : les {@code res/} des AAR du
 * classpath d'exécution sont compilés AVANT ceux du module et passés à la liaison
 * dans le même ordre (les ressources de l'application ont priorité — le motif
 * {@code --auto-add-overlay}) ; les paquets des manifestes d'AAR rejoignent
 * {@code --extra-packages}, qui génère le {@code R} de CHAQUE bibliothèque avec
 * les identifiants finaux de l'application (les classes d'un AAR référencent
 * leur {@code R} propre) ; les manifestes d'AAR sont FUSIONNÉS dans celui de
 * l'application (voir {@link FusionManifestes} — sans les
 * {@code <provider>}/{@code <service>} des bibliothèques, l'APK plante) ; les
 * assets d'AAR sont liés comme ceux du module. Les AAR runtime-seulement
 * (dépendances {@code implementation} d'un module frère bibliothèque)
 * contribuent aussi : AGP fusionne depuis le classpack d'exécution.</p>
 *
 * <p>Les diagnostics aapt2 (fichier/ligne/colonne) sont convertis en diagnostics
 * structurés ; l'échec du binaire lui-même est distingué de l'échec des entrées par
 * l'autotest intégré à {@link Aapt2Tool}.</p>
 */
public final class ProcessResourcesTask implements Task {

    /** Version du code de cette tâche (chantier 7 : la variante release). */
    static final String TASK_VERSION = "5";

    private final ForgeModule module;
    private final ProjectLayout layout;
    private final Aapt2Tool aapt2;
    private final Path androidJar;
    private final Path classpathFile;
    /** La variante construite (debug — le quotidien ; release — chantier 7). */
    private final String variant;
    /** La sortie en format PROTO (la matière du bundle AAB — chantier 7). */
    private final boolean protoFormat;
    /** Le nom de la tâche (processResources, processResourcesRelease, linkResourcesBundle). */
    private final String taskName;

    /**
     * Crée la tâche pour la variante DEBUG (la forme historique).
     *
     * @param module     module Android (facette obligatoire).
     * @param layout     disposition du projet.
     * @param aapt2      outil aapt2 résolu (composant installé, SDK ou test).
     * @param androidJar jar de la plate-forme cible.
     * @param classpathFile fichier de classpath Maven résolu (parties AAR).
     */
    public ProcessResourcesTask(ForgeModule module, ProjectLayout layout, Aapt2Tool aapt2,
                                Path androidJar, Path classpathFile) {
        this(module, layout, aapt2, androidJar, classpathFile,
                ProjectLayout.VARIANT_DEBUG, false, "processDebugResources");
    }

    /**
     * Crée la tâche pour une VARIANTE donnée (chantier 7) : la liaison
     * release emporte les règles de CONSERVATION du manifeste ({@code --proguard},
     * le geste d'AGP — elles nourrissent R8) ; la liaison BUNDLE emporte le
     * format PROTO ({@code --proto-format}, la matière de l'AAB).
     *
     * @param module     module Android (facette obligatoire).
     * @param layout     disposition du projet.
     * @param aapt2      outil aapt2 résolu.
     * @param androidJar jar de la plate-forme cible.
     * @param classpathFile fichier de classpath Maven résolu.
     * @param variante   la variante ({@code debug} ou {@code release}).
     * @param proto      la sortie en format proto (bundle).
     * @param nomTâche   le nom de la tâche (sans le préfixe module).
     */
    public ProcessResourcesTask(ForgeModule module, ProjectLayout layout,
                                Aapt2Tool aapt2, Path androidJar,
                                Path classpathFile, String variant,
                                boolean protoFormat, String taskName) {
        this.module = module;
        this.layout = layout;
        this.aapt2 = aapt2;
        this.androidJar = androidJar;
        this.classpathFile = classpathFile;
        this.variant = variant;
        this.protoFormat = protoFormat;
        this.taskName = taskName;
    }

    @Override
    public String name() {
        return module.name() + ":" + taskName;
    }

    @Override
    public List<String> dependencies() {
        return List.of(module.name() + ":resolveDependencies");
    }

    @Override
    public TaskIO io() {
        jo.forge.engine.model.AndroidFacet facet = module.android().orElseThrow();
        List<Path> entries = new ArrayList<>();
        entries.add(manifest());
        entries.addAll(directoriesExisting(facet.resourceDirs()));
        entries.addAll(directoriesExisting(facet.assetDirs()));
        return new TaskIO(List.of(classpathFile), entries,
                java.util.Map.ofEntries(
                        Map.entry("namespace", facet.namespace()),
                        Map.entry("minSdk", Integer.toString(facet.minSdk())),
                        Map.entry("targetSdk", Integer.toString(facet.targetSdk())),
                        Map.entry("versionCode", Integer.toString(facet.versionCode())),
                        Map.entry("versionName", facet.versionName()),
                        Map.entry("applicationId", facet.applicationIdEffective()),
                        Map.entry("aapt2", aapt2.binary().toString()),
                        // v0.4.8 : la plate-forme de liaison participe à
                        // l'empreinte — une substitution (platform-34 à la
                        // place de platform-35, voir AndroidToolsLocator)
                        // relie, le cache ne sert pas l'ancienne liaison.
                        Map.entry("androidJar", androidJar.toString()),
                        // Constat F4 : les resValue participent à l'empreinte.
                        Map.entry("resValues", resValuesSerialized(facet)),
                        // Chantier 7 : la variante et le format participent.
                        Map.entry("variante", variant),
                        Map.entry("proto", Boolean.toString(protoFormat))),
                // Chantier 7 : les règles de conservation ne sont une SORTIE
                // que des liaisons qui les produisent (--proguard : release,
                // bundle) — la déclarer pour la debug la rendrait à jamais
                // périmée (l'oracle vérifie l'EXISTENCE des sorties).
                ProjectLayout.VARIANT_DEBUG.equals(variant)
                        ? List.of(apkBase(), sourcesR())
                        : List.of(apkBase(), sourcesR(), proguardRules()),
                TASK_VERSION);
    }

    @Override
    public void execute(TaskContext context)
            throws IOException, InterruptedException {
        context.checkCancelled();
        jo.forge.engine.model.AndroidFacet facet = module.android().orElseThrow();
        Path compiled = layout.intermediatesDir(module.name())
                .resolve("aapt2-compile").resolve(variant)
                .resolve(protoFormat ? "proto" : "apk");
        List<ClasspathFile.Entered> aars = aars(context);
        List<Path> archivesLibraries = new ArrayList<>();
        List<Path> archivesModule = new ArrayList<>();
        int index = 0;
        // 1. Les ressources des AAR (priorité basse) : chaque res/ compilé
        // séparément, ordre du classpath résolu.
        for (ClasspathFile.Entered aar : aars) {
            Path res = aar.exploded().resolve("res");
            if (!Files.isDirectory(res)) {
                continue;
            }
            context.checkCancelled();
            Path archive = compiled.resolve("res-aar-" + index++ + ".zip");
            aapt2.compiler(res, archive, context.diagnostics());
            archivesLibraries.add(archive);
        }
        // 2. Les ressources du module ensuite (priorité haute — la BASE
        // positionnelle recouvre toutes les surcouches).
        for (Path resDir : directoriesExisting(facet.resourceDirs())) {
            context.checkCancelled();
            Path archive = compiled.resolve("res-" + index++ + ".zip");
            aapt2.compiler(resDir, archive, context.diagnostics());
            archivesModule.add(archive);
            context.logger().debug(context.texts().resourcesCompiled(
                    resDir.getFileName().toString()));
        }
        // 2 bis. Constat F4 : les resValue ('string', 'env', 'dev') deviennent
        // des entrées values du R — générées comme AGP (generated/res/resValues),
        // compilées en PRIORITÉ MAXIMALE (la resValue du module ombrage les
        // bibliothèques). Chantier 7 : la variante release SURCOUCHE les
        // valeurs debug (même nom : la release gagne — sémantique AGP).
        List<jo.forge.engine.model.AndroidFacet.ResValue> resValues =
                resValuesOf(facet);
        if (!resValues.isEmpty()) {
            context.checkCancelled();
            Path generated = writeResValues(resValues);
            Path archive = compiled.resolve("res-" + index++ + ".zip");
            aapt2.compiler(generated, archive, context.diagnostics());
            archivesModule.add(archive);
            context.logger().info(context.texts()
                    .resValuesGenerated(resValues.size()));
        }
        context.checkCancelled();
        // 3. Manifeste fusionné (bibliothèques) et paquets additionnels (R).
        List<Path> manifestsLibraries = new ArrayList<>();
        Set<String> packagesAdditional = new LinkedHashSet<>();
        for (ClasspathFile.Entered aar : aars) {
            Path manifest = aar.exploded().resolve("AndroidManifest.xml");
            if (Files.isRegularFile(manifest)) {
                manifestsLibraries.add(manifest);
                pkgOf(manifest).ifPresent(packagesAdditional::add);
            }
        }
        Path manifestMerged = layout.intermediatesDir(module.name())
                .resolve("merged-manifest").resolve(variant)
                .resolve("AndroidManifest.xml");
        int additions = ManifestMerger.merge(manifest(), manifestsLibraries,
                facet.markersOfManifest(), facet.applicationIdEffective(),
                manifestMerged);
        if (additions > 0) {
            context.logger().info(context.texts().manifestAdditions(additions,
                    manifestsLibraries.size()));
        }
        // Chantier 9, étape 2 (D-40) : les DÉCORATIONS DEBUG — débogable (le
        // geste d'AGP) et le fournisseur d'échange à chaud quand la
        // bibliothèque est embarquée dans le moteur. La RELEASE n'est JAMAIS
        // décorée : une application non débogable n'a rien à y gagner.
        if (ProjectLayout.VARIANT_DEBUG.equals(variant)) {
            boolean echange = SwapLibrary.available();
            ManifestMerger.decorateDebug(manifestMerged,
                    facet.applicationIdEffective(), echange);
            if (echange) {
                context.logger().info(context.texts().swapManifestArmed());
            }
        }
        // 4. Les assets : ceux des AAR, puis ceux du module.
        List<Path> assets = new ArrayList<>();
        for (ClasspathFile.Entered aar : aars) {
            Path dir = aar.exploded().resolve("assets");
            if (Files.isDirectory(dir)) {
                assets.add(dir);
            }
        }
        assets.addAll(directoriesExisting(facet.assetDirs()));
        // Correctif v0.4.6 : les surcouches -R veulent l'ordre CROISSANT de
        // priorité (la dernière recouvre et VOIT les précédentes). Le
        // classpath résolu est racines-d'abord (les dépendances directes
        // avant leurs fermetures) : l'inverser met les dépendances profondes
        // d'abord et les directes en dernier — elles recouvrent, la même
        // priorité que Gradle. Les manifestes, eux, veulent priorité
        // DÉCROISSANTE (ManifestMerger : le premier gagne) : l'ordre du
        // classpath reste le leur, l'inversion ne touche QUE les surcouches.
        List<Path> overlaysLibraries = new ArrayList<>(archivesLibraries);
        java.util.Collections.reverse(overlaysLibraries);
        aapt2.link(overlaysLibraries, archivesModule, manifestMerged, androidJar,
                facet.namespace(),
                List.copyOf(packagesAdditional), facet.minSdk(),
                facet.targetSdk(), facet.versionCode(), facet.versionName(),
                apkBase(), sourcesR(), assets,
                // Chantier 7 : les règles de conservation du manifeste (R8)
                // et le format proto (bundle) sur les liaisons non-debug.
                ProjectLayout.VARIANT_RELEASE.equals(variant) || protoFormat
                        ? proguardRules() : null,
                protoFormat,
                context.diagnostics());
        context.logger().info(context.texts().resourcesLinked(
                archivesLibraries.size() + archivesModule.size(),
                apkBase().getFileName().toString(), packagesAdditional.size()));
    }

    /** Les entrées AAR du classpath d'exécution (celles qui sont packagées). */
    private List<ClasspathFile.Entered> aars(TaskContext context) throws IOException {
        if (!Files.isRegularFile(classpathFile)) {
            return List.of();
        }
        List<ClasspathFile.Entered> aars = new ArrayList<>();
        for (ClasspathFile.Entered entered : ClasspathFile.readEntriesExecution(
                classpathFile)) {
            if (entered.isAar() && Files.isDirectory(entered.exploded())) {
                aars.add(entered);
            }
        }
        return aars;
    }

    /** Le paquet d'un manifeste d'AAR (attribut package). */
    private static java.util.Optional<String> pkgOf(Path manifest) {
        try {
            String text = Files.readString(manifest, java.nio.charset.StandardCharsets.UTF_8);
            java.util.regex.Matcher finder = java.util.regex.Pattern.compile(
                    "<manifest\\b[^>]*\\bpackage\\s*=\\s*\"([^\"]+)\"").matcher(text);
            return finder.find()
                    ? java.util.Optional.of(finder.group(1))
                    : java.util.Optional.empty();
        } catch (IOException unreadable) {
            return java.util.Optional.empty();
        }
    }

    /** Manifeste du module. */
    Path manifest() {
        return layout.moduleDir(module.name())
                .resolve(module.android().orElseThrow().manifest());
    }

    /**
     * Écrit les {@code values} des resValue (constat F4) :
     * {@code generated/res/resValues/values/gradleResValues.xml}, le même nom
     * de fichier qu'AGP — une entrée par resValue, échappée pour XML.
     *
     * @return le répertoire racine à compiler par aapt2.
     */
    private Path writeResValues(
            List<jo.forge.engine.model.AndroidFacet.ResValue> resValues)
            throws IOException {
        Path dir = layout.buildDir(module.name()).resolve("generated")
                .resolve("res").resolve("resValues").resolve(variant);
        Path values = dir.resolve("values");
        Files.createDirectories(values);
        StringBuilder xml = new StringBuilder();
        xml.append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<resources>\n");
        for (jo.forge.engine.model.AndroidFacet.ResValue resValue : resValues) {
            xml.append("  <").append(resValue.type())
                    .append(" name=\"").append(escaped(resValue.name()))
                    .append("\">").append(escaped(resValue.value()))
                    .append("</").append(resValue.type()).append(">\n");
        }
        xml.append("</resources>\n");
        Files.writeString(values.resolve("gradleResValues.xml"), xml);
        return dir;
    }

    /** L'échappement XML d'une valeur de resValue. */
    private static String escaped(String raw) {
        return raw.replace("&", "&amp;").replace("<", "&lt;")
                .replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&apos;");
    }

    /** Les resValue sérialisées pour l'empreinte (déterministe, lue du modèle). */
    private String resValuesSerialized(jo.forge.engine.model.AndroidFacet facet) {
        List<jo.forge.engine.model.AndroidFacet.ResValue> resValues =
                resValuesOf(facet);
        if (resValues.isEmpty()) {
            return "";
        }
        StringBuilder serialized = new StringBuilder();
        for (jo.forge.engine.model.AndroidFacet.ResValue resValue : resValues) {
            if (!serialized.isEmpty()) {
                serialized.append(';');
            }
            serialized.append(resValue.type()).append(':')
                    .append(resValue.name()).append('=').append(resValue.value());
        }
        return serialized.toString();
    }

    /** APK de base (ressources + manifeste, sans dex). */
    Path apkBase() {
        return layout.intermediatesDir(module.name())
                .resolve("linked-resources").resolve(variant)
                .resolve(protoFormat ? "base-proto.apk" : "base.apk");
    }

    /** Les règles de conservation du manifeste (la sortie --proguard, R8). */
    Path proguardRules() {
        return layout.intermediatesDir(module.name())
                .resolve("linked-resources").resolve(variant)
                .resolve(protoFormat ? "keep-rules-proto.pro" : "keep-rules.pro");
    }

    /** Répertoire des sources R générées. */
    Path sourcesR() {
        return layout.buildDir(module.name()).resolve("generated")
                .resolve("r").resolve(variant);
    }

    /**
     * Les resValue de la liaison : celles de la facette, SURCOUCHÉES par
     * celles de la variante RELEASE quand c'est elle qu'on lie (chantier 7 —
     * même nom : la release gagne, sémantique AGP).
     */
    private List<jo.forge.engine.model.AndroidFacet.ResValue> resValuesOf(
            jo.forge.engine.model.AndroidFacet facet) {
        if (!ProjectLayout.VARIANT_RELEASE.equals(variant)
                || facet.release().resValues().isEmpty()) {
            return facet.resValues();
        }
        java.util.Map<String, jo.forge.engine.model.AndroidFacet.ResValue> merged =
                new java.util.LinkedHashMap<>();
        for (jo.forge.engine.model.AndroidFacet.ResValue value : facet.resValues()) {
            merged.put(value.name(), value);
        }
        for (jo.forge.engine.model.AndroidFacet.ResValue value
                : facet.release().resValues()) {
            merged.put(value.name(), value);
        }
        return List.copyOf(merged.values());
    }

    private List<Path> directoriesExisting(List<String> paths) {
        List<Path> result = new ArrayList<>();
        for (String path : paths) {
            Path dir = layout.moduleDir(module.name()).resolve(path);
            if (Files.isDirectory(dir)) {
                result.add(dir);
            }
        }
        return result;
    }
}

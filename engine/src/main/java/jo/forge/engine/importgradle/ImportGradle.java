package jo.forge.engine.importgradle;

import jo.forge.engine.model.AndroidFacet;
import jo.forge.engine.model.DependencyScope;
import jo.forge.engine.model.ForgeModel;
import jo.forge.engine.model.ForgeModule;
import jo.forge.engine.model.ModelException;
import jo.forge.engine.model.ModuleDependency;
import jo.forge.engine.model.ModuleType;
import jo.forge.engine.pipeline.ProjectLayout;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Import STATIQUE de scripts Gradle (Groovy DSL et KTS) vers le modèle déclaratif
 * {@code forge.json} (étape 13, branche L0 : branchée au moteur via
 * {@code ProjectModelLoader}).
 *
 * <p>Principe : aucun code Gradle n'est évalué — les constructions usuelles sont
 * reconnues par motif, tout le reste est ignoré avec un avertissement. C'est la
 * limite assumée de l'import statique (le moteur de référence fait pareil, et
 * exécuter du Groovy arbitraire serait un risque d'exécution de code).</p>
 *
 * <p>Correctifs L0 (constats F-1, F-2, F-4, F-5, F-8 du rapport d'analyse) :</p>
 * <ul>
 *   <li><b>F-1</b> — les formes parenthésées du KTS sont reconnues :
 *       {@code id("com.android.application")}, {@code implementation("g:a:v")},
 *       {@code implementation(project(":x"))} comme leurs formes Groovy ;</li>
 *   <li><b>F-2</b> — le découpage en segments suit l'état des chaînes et des
 *       commentaires : une accolade DANS une interpolation {@code "${v}"} ne ferme
 *       plus le bloc {@code dependencies} (les dépendances suivantes ne
 *       disparaissent plus) ;</li>
 *   <li><b>F-4</b> — les dépôts de {@code dependencyResolutionManagement} du
 *       {@code settings.gradle} sont lus (la forme Gradle 7+) ; {@code pluginManagement}
 *       reste hors périmètre (dépôts de PLUGINS, jamais résolus par Forge) ;</li>
 *   <li><b>F-5</b> — un {@code include} multi-lignes (parenthèses ou virgules en
 *       continuation) est réuni en un segment, et un module imbriqué
 *       {@code :libs:core} vit dans le répertoire {@code libs/core} (le nom Gradle
 *       reste la clé du modèle, {@code ProjectLayout} traduit) ;</li>
 *   <li><b>F-8</b> — les commentaires {@code //} et {@code /* *&#47;} sont retirés
 *       AVANT l'analyse : plus aucun avertissement parasite sur du commentaire.</li>
 * </ul>
 *
 * <p>Reconnu : {@code include} du {@code settings.gradle} ; blocs
 * <code>plugins</code> ({@code java-library}, {@code com.android.application},
 * {@code com.android.library} — et le langage : {@code org.jetbrains.kotlin.*}
 * importe le module comme Kotlin, v0.2.18) ; {@code repositories}
 * ({@code google()}, {@code mavenCentral()}) ; {@code dependencies}
 * ({@code implementation}, {@code api}, {@code compileOnly}, {@code runtimeOnly},
 * notation {@code 'g:a:v'} et {@code project(':x')}) ; bloc {@code android}
 * ({@code namespace}, {@code defaultConfig} avec {@code applicationId},
 * {@code minSdk}/{@code minSdkVersion}, {@code targetSdk}/{@code targetSdkVersion},
 * {@code compileSdk}, {@code versionCode}, {@code versionName},
 * {@code buildConfigField}, {@code manifestPlaceholders} sur une ligne) ;
 * {@code buildFeatures} ({@code viewBinding}/{@code buildConfig}, v0.2.18) ;
 * {@code compileOptions.sourceCompatibility} (→ niveau Java du module, v0.2.18).
 * Les interpolations {@code ${v}} ne sont pas résolues (lot L2) : la dépendance
 * reste dans le modèle AVEC un avertissement — jamais une disparation silencieuse.</p>
 */
public final class ImportGradle {

    /** Segments structurels d'un bloc (accolades) : jamais du contenu. */
    private static final Set<String> STRUCTURAL = Set.of("{", "}");

    /** Dépôt Maven Central (URL stable). */
    private static final String MAVEN_CENTRAL = "https://repo.maven.apache.org/maven2";

    /** Dépôt Google Maven. */
    private static final String GOOGLE_MAVEN = "https://dl.google.com/dl/android/maven2";

    /** include ':a', ':b' (avec guillemets simples ou doubles). */
    private static final Pattern INCLUSION = Pattern.compile(
            "['\"]:([^'\"]+)['\"]");

    /** Dépendance en notation chaîne : implementation 'g:a:v' / implementation("g:a:v"). */
    private static final Pattern DÉPENDANCE_CHAÎNE = Pattern.compile(
            "^\\s*(implementation|api|compileOnly|runtimeOnly)\\s*\\(?\\s*['\"]([^'\"]+)['\"].*$");

    /** Dépendance de projet : implementation project(':x') / implementation(project(":x")). */
    private static final Pattern DÉPENDANCE_PROJET = Pattern.compile(
            "^\\s*(implementation|api|compileOnly|runtimeOnly)\\s*\\(?\\s*project\\s*\\("
            + "\\s*['\"]?:?([^'\"\\s]+)['\"]\\s*\\).*$");

    /** Appel de dépôt : google() / mavenCentral(). */
    private static final Pattern DÉPÔT = Pattern.compile(
            "^\\s*(google|mavenCentral)\\s*\\(\\s*\\)\\s*$");

    /** Plugin : id 'x' / id "x" / id("x") version "1.0" (Groovy et KTS). */
    private static final Pattern PLUGIN = Pattern.compile(
            "^\\s*id\\s*\\(?\\s*['\"]([^'\"]+)['\"].*$");

    /** Affectation simple : clef 'valeur' / clef "valeur" (sans typage). */
    private static final Pattern AFFECTATION_CHAÎNE = Pattern.compile(
            "^\\s*(namespace|applicationId)\\s+['\"]([^'\"]+)['\"].*$");

    /** Affectation numérique : minSdk 28 / targetSdkVersion 34 / compileSdk 34 / versionCode 2. */
    private static final Pattern AFFECTATION_NOMBRE = Pattern.compile(
            "^\\s*(minSdk|minSdkVersion|targetSdk|targetSdkVersion|compileSdk|"
                    + "compileSdkVersion|versionCode)\\s+(\\d+)\\s*$");

    /** Affectation de chaîne quotée : versionName "1.1" / versionName = "1.1". */
    private static final Pattern AFFECTATION_VERSION_NOM = Pattern.compile(
            "^\\s*(versionName|applicationIdSuffix|namespace)\\s*[=]?\\s*['\"]([^'\"]+)['\"]\\s*$");

    /** Fonctionnalité de build : viewBinding true / buildConfig = true (Groovy et KTS). */
    private static final Pattern FONCTIONNALITÉ_BUILD = Pattern.compile(
            "^\\s*(viewBinding|buildConfig)\\s*[=]?\\s*(true|false)\\s*$");

    /** buildConfigField 'Type', 'NOM', '"valeur"' (guillemets simples ou doubles). */
    private static final Pattern CHAMP_BUILD_CONFIG = Pattern.compile(
            "^\\s*buildConfigField\\s*[(]?\\s*['\"]([^'\"]+)['\"]\\s*,\\s*['\"]([^'\"]+)['\"]\\s*,\\s*['\"](.*)['\"]\\s*[)]?\\s*$");

    /** manifestPlaceholders = [clef: "valeur", …] (une seule ligne). */
    private static final Pattern MARQUEURS_MANIFESTE = Pattern.compile(
            "^\\s*manifestPlaceholders\\s*[=]?\\s*\\[(.*)]\\s*$");

    /** sourceCompatibility JavaVersion.VERSION_17 / "17" / '1.8' (Groovy et KTS). */
    private static final Pattern COMPATIBILITÉ_SOURCE = Pattern.compile(
            "^\\s*sourceCompatibility\\s*[=]?\\s*(?:JavaVersion\\.)?VERSION_(\\d+(?:_\\d+)?)\\s*$");

    /** sourceCompatibility quotée : "17" ou '1.8'. */
    private static final Pattern COMPATIBILITÉ_SOURCE_QUOTÉE = Pattern.compile(
            "^\\s*sourceCompatibility\\s*[=]?\\s*['\"]([0-9._]+)['\"]\\s*$");

    /** Marque d'interpolation dans une coordonnée : ${v} ou $v (résolution au lot L2). */
    private static final Pattern INTERPOLATION = Pattern.compile(
            "\\$\\{[^\\}]*\\}|\\$[A-Za-z][A-Za-z0-9_]*");

    private final List<String> avertissements = new ArrayList<>();

    private ImportGradle() {
    }

    /**
     * Importe un projet Gradle (répertoire contenant {@code settings.gradle}).
     *
     * @param racineGradle racine du projet Gradle.
     * @return le modèle Forge équivalent (validé par le constructeur du modèle).
     * @throws ModelException si le projet est illisible ou incohérent.
     */
    public static ForgeModel importer(Path racineGradle) {
        ImportGradle importateur = new ImportGradle();
        return importateur.lire(racineGradle);
    }

    /**
     * Importe en retournant aussi les avertissements (constructions non reconnues).
     *
     * @param racineGradle racine du projet Gradle.
     * @return le modèle et les avertissements.
     */
    public static RésultatImport importerAverti(Path racineGradle) {
        ImportGradle importateur = new ImportGradle();
        ForgeModel modèle = importateur.lire(racineGradle);
        return new RésultatImport(modèle, List.copyOf(importateur.avertissements));
    }

    /** Résultat d'un import avec avertissements. */
    public record RésultatImport(ForgeModel modèle, List<String> avertissements) {
    }

    private ForgeModel lire(Path racine) {
        Path réglages = premierExistant(racine, "settings.gradle", "settings.gradle.kts");
        if (réglages == null) {
            throw new ModelException("Aucun settings.gradle dans " + racine
                    + " : ce n'est pas un projet Gradle");
        }
        List<String> segmentsRéglages = segments(réglages);
        Set<String> nomsModules = new LinkedHashSet<>();
        for (String segment : segmentsRéglages) {
            if (segment.startsWith("include")) {
                Matcher inclusion = INCLUSION.matcher(segment);
                while (inclusion.find()) {
                    nomsModules.add(inclusion.group(1));
                }
            }
        }
        if (nomsModules.isEmpty()) {
            throw new ModelException("settings.gradle n'inclut aucun module");
        }

        // Dépôts (F-4) : dependencyResolutionManagement du settings.gradle (la
        // forme Gradle 7+), puis ceux du build racine, puis ceux des modules —
        // chacun complète la sémantique de repli de Gradle. pluginManagement
        // reste hors périmètre : ses dépôts servent aux PLUGINS, jamais résolus
        // par le moteur.
        Set<String> dépôts = new LinkedHashSet<>();
        dépôts.addAll(dépôtsDe(blockSegments(segmentsRéglages,
                "dependencyResolutionManagement", false)));
        Path buildRacine = premierExistant(racine, "build.gradle", "build.gradle.kts");
        if (buildRacine != null) {
            dépôts.addAll(dépôtsDe(segments(buildRacine)));
        }

        List<ForgeModule> modules = new ArrayList<>();
        for (String nom : nomsModules) {
            modules.add(lireModule(racine, nom, dépôts));
        }
        return new ForgeModel(ForgeModel.CURRENT_MODEL_VERSION,
                new ArrayList<>(dépôts), modules);
    }

    private ForgeModule lireModule(Path racine, String nom, Set<String> dépôts) {
        // F-5 : le nom Gradle d'un module imbriqué (« :libs:core ») désigne le
        // répertoire traduit (« libs/core ») — le nom reste la clé du modèle.
        Path répertoire = racine.resolve(ProjectLayout.toModuleDirectory(nom));
        Path script = premierExistant(répertoire, "build.gradle", "build.gradle.kts");
        if (script == null) {
            avertissements.add("module " + nom + " : aucun build.gradle, module "
                    + "java-library vide supposé");
            return new ForgeModule(nom, ModuleType.JAVA_LIBRARY,
                    ForgeModule.DEFAULT_JAVA_RELEASE,
                    java.util.List.of("src/main/java"),
                    java.util.List.of("src/main/resources"),
                    List.of(), java.util.Optional.empty());
        }
        List<String> segments = segments(script);
        Set<String> plugins = pluginsDe(segments);
        dépôts.addAll(dépôtsDe(segments));
        List<ModuleDependency> dépendances = dépendancesDe(nom, segments);
        // Langage : un plugin Kotlin importe le module comme Kotlin (le plugin
        // multiplateforme reste une évolution — import best-effort avec
        // avertissement).
        String langage = ForgeModule.LANGUAGE_JAVA;
        for (String plugin : plugins) {
            if (plugin.startsWith("org.jetbrains.kotlin.multiplatform")) {
                avertissements.add("module " + nom + " : Kotlin Multiplatform non "
                        + "livré — import best-effort comme un module Kotlin "
                        + "(ensembles de sources non reconnus)");
                langage = ForgeModule.LANGUAGE_KOTLIN;
            } else if (plugin.startsWith("org.jetbrains.kotlin.")) {
                langage = ForgeModule.LANGUAGE_KOTLIN;
            }
        }
        int niveauJava = niveauJavaDe(segments);

        if (plugins.contains("com.android.application")
                || plugins.contains("com.android.library")) {
            return moduleAndroid(nom, segments, dépendances,
                    plugins.contains("com.android.application"), langage, niveauJava);
        }
        return new ForgeModule(nom, ModuleType.JAVA_LIBRARY, niveauJava,
                java.util.List.of("src/main/java"),
                java.util.List.of("src/main/resources"),
                dépendances, java.util.Optional.empty(), langage);
    }

    private ForgeModule moduleAndroid(String nom, List<String> segments,
            List<ModuleDependency> dépendances, boolean application, String langage,
            int niveauJava) {
        // Le bloc android (y compris ses sous-blocs defaultConfig, buildFeatures,
        // compileOptions…) est extrait par profondeur — les affectations reconnues
        // s'y lisent, imbriquées ou pas.
        List<String> blocAndroid = blockSegments(segments, "android", false);
        Map<String, String> chaînes = new LinkedHashMap<>();
        Map<String, Integer> nombres = new LinkedHashMap<>();
        for (String segment : blocAndroid) {
            if (STRUCTURAL.contains(segment)) {
                continue;
            }
            Matcher chaîne = AFFECTATION_CHAÎNE.matcher(segment);
            if (chaîne.matches()) {
                chaînes.putIfAbsent(chaîne.group(1), chaîne.group(2));
            }
            Matcher chaîneVersion = AFFECTATION_VERSION_NOM.matcher(segment);
            if (chaîneVersion.matches()) {
                chaînes.putIfAbsent(chaîneVersion.group(1), chaîneVersion.group(2));
            }
            Matcher nombre = AFFECTATION_NOMBRE.matcher(segment);
            if (nombre.matches()) {
                nombres.putIfAbsent(nombre.group(1), Integer.parseInt(nombre.group(2)));
            }
        }
        int minSdk = premierNombre(nombres, 28, "minSdk", "minSdkVersion");
        int targetSdk = premierNombre(nombres,
                premierNombre(nombres, 34, "compileSdk", "compileSdkVersion"),
                "targetSdk", "targetSdkVersion");
        String namespace = chaînes.get("namespace");
        if (namespace == null) {
            namespace = chaînes.get("applicationId");
        }
        if (namespace == null && application) {
            throw new ModelException("module " + nom + " : ni namespace ni "
                    + "applicationId dans le bloc android — précisez-en un pour "
                    + "l'import (le modèle Forge l'exige)");
        }
        if (namespace == null) {
            namespace = "import." + nom.replace(':', '.');
        }
        // Génération de code et constantes de build (v0.2.18 — sémantique AGP).
        boolean buildConfig = false;
        boolean viewBinding = false;
        List<AndroidFacet.BuildConfigField> champs = new ArrayList<>();
        Map<String, String> marqueurs = new LinkedHashMap<>();
        for (String segment : blocAndroid) {
            if (STRUCTURAL.contains(segment)) {
                continue;
            }
            Matcher fonctionnalité = FONCTIONNALITÉ_BUILD.matcher(segment);
            if (fonctionnalité.matches()) {
                boolean valeur = "true".equals(fonctionnalité.group(2));
                if ("viewBinding".equals(fonctionnalité.group(1))) {
                    viewBinding = valeur;
                } else {
                    buildConfig = valeur;
                }
                continue;
            }
            Matcher champ = CHAMP_BUILD_CONFIG.matcher(segment);
            if (champ.matches()) {
                try {
                    champs.add(new AndroidFacet.BuildConfigField(champ.group(1),
                            champ.group(2),
                            décoderLittéral(champ.group(3))));
                } catch (ModelException invalide) {
                    avertissements.add("module " + nom + " : " + invalide.getMessage());
                }
                continue;
            }
            Matcher marqueursLigne = MARQUEURS_MANIFESTE.matcher(segment);
            if (marqueursLigne.matches()) {
                marqueurs.putAll(cartographieSimple(marqueursLigne.group(1)));
                continue;
            }
            if (segment.contains("manifestPlaceholders")) {
                avertissements.add("module " + nom + " : manifestPlaceholders "
                        + "multi-lignes non reconnu — déclarez-les dans forge.json");
            }
        }
        int versionCode = premierNombre(nombres, AndroidFacet.VERSION_CODE_DÉFAUT,
                "versionCode");
        String versionName = chaînes.get("versionName") != null
                ? chaînes.get("versionName") : AndroidFacet.VERSION_NOM_DÉFAUT;
        AndroidFacet facette = new AndroidFacet("src/main/AndroidManifest.xml",
                List.of("src/main/res"), List.of("src/main/assets"), minSdk,
                targetSdk, chaînes.get("applicationId"), namespace, versionCode,
                versionName, new AndroidFacet.BuildFeatures(buildConfig, viewBinding),
                champs, marqueurs);
        // Sources par convention du langage (celles du codec) : un module
        // Android Gradle vit en src/main/java, le plugin Kotlin y ajoute
        // src/main/kotlin. Les DÉCLARER (et pas laisser vide) fait que le
        // modèle importé compile réellement ses sources — et survit au
        // round-trip du codec.
        List<String> sources = ForgeModule.LANGUAGE_KOTLIN.equals(langage)
                ? List.of("src/main/kotlin", "src/main/java")
                : List.of("src/main/java");
        return new ForgeModule(nom,
                application ? ModuleType.APPLICATION : ModuleType.ANDROID_LIBRARY,
                niveauJava, sources, java.util.List.of("src/main/resources"),
                dépendances, java.util.Optional.of(facette), langage);
    }

    /**
     * Le troisième argument de {@code buildConfigField} est une chaîne GROOVY
     * délimitée par des quotes : le littéral est DÉCODÉ (un {@code \\"} devient
     * un guillemet — c'est l'expression Java qu'AGP écrit telle quelle dans la
     * classe générée).
     */
    private static String décoderLittéral(String littéral) {
        StringBuilder texte = new StringBuilder(littéral.length());
        for (int i = 0; i < littéral.length(); i++) {
            char caractère = littéral.charAt(i);
            if (caractère == '\\' && i + 1 < littéral.length()) {
                i++;
                texte.append(littéral.charAt(i));
            } else {
                texte.append(caractère);
            }
        }
        return texte.toString();
    }

    /**
     * Le niveau Java du module : {@code compileOptions.sourceCompatibility}
     * ({@code JavaVersion.VERSION_17} ou "1.8" quotée) — défaut 17 sinon.
     */
    private int niveauJavaDe(List<String> segments) {
        for (String segment : segments) {
            Matcher version = COMPATIBILITÉ_SOURCE.matcher(segment);
            if (version.matches()) {
                return niveauDepuisVersion(version.group(1));
            }
            Matcher quotée = COMPATIBILITÉ_SOURCE_QUOTÉE.matcher(segment);
            if (quotée.matches()) {
                return niveauDepuisVersion(quotée.group(1).replace('.', '_'));
            }
        }
        return ForgeModule.DEFAULT_JAVA_RELEASE;
    }

    /** VERSION_1_8 → 8, VERSION_17 → 17. */
    private static int niveauDepuisVersion(String forme) {
        if (forme.startsWith("1_")) {
            forme = forme.substring(2);
        }
        try {
            return Integer.parseInt(forme);
        } catch (NumberFormatException pasUnNiveau) {
            return ForgeModule.DEFAULT_JAVA_RELEASE;
        }
    }

    /**
     * Une carte Groovy d'une seule ligne : {@code clef: "valeur", autre: 'x'} →
     * table Java (les valeurs non quotées deviennent des avertissements).
     */
    private Map<String, String> cartographieSimple(String corps) {
        Map<String, String> carte = new LinkedHashMap<>();
        for (String paire : corps.split(",")) {
            if (paire.isBlank()) {
                continue;
            }
            Matcher entrée = java.util.regex.Pattern.compile(
                            "^\\s*([^:,]+?)\\s*:\\s*['\"]([^'\"]*)['\"]\\s*$")
                    .matcher(paire);
            if (entrée.matches()) {
                carte.put(entrée.group(1), entrée.group(2));
            } else {
                avertissements.add("entrée manifestPlaceholders non reconnue : "
                        + paire.trim());
            }
        }
        return carte;
    }

    private Set<String> dépôtsDe(List<String> segments) {
        Set<String> dépôts = new LinkedHashSet<>();
        for (String segment : blockSegments(segments, "repositories", false)) {
            if (STRUCTURAL.contains(segment)) {
                continue;
            }
            Matcher dépôt = DÉPÔT.matcher(segment);
            if (dépôt.matches()) {
                if ("google".equals(dépôt.group(1))) {
                    dépôts.add(GOOGLE_MAVEN);
                } else {
                    dépôts.add(MAVEN_CENTRAL);
                }
            } else {
                avertissements.add("dépôt non reconnu, ignoré : " + segment);
            }
        }
        return dépôts;
    }

    private Set<String> pluginsDe(List<String> segments) {
        Set<String> plugins = new LinkedHashSet<>();
        for (String segment : blockSegments(segments, "plugins", false)) {
            if (STRUCTURAL.contains(segment)) {
                continue;
            }
            Matcher plugin = PLUGIN.matcher(segment);
            if (plugin.matches()) {
                plugins.add(plugin.group(1));
            } else {
                avertissements.add("plugin non reconnu, ignoré : " + segment);
            }
        }
        return plugins;
    }

    private List<ModuleDependency> dépendancesDe(String nom, List<String> segments) {
        List<ModuleDependency> dépendances = new ArrayList<>();
        // Enfants DIRECTS seulement : les dépendances d'un sous-bloc (constraints,
        // …) ne deviennent pas des dépendances du module — elles sont signalées.
        for (String segment : blockSegments(segments, "dependencies", true)) {
            if (STRUCTURAL.contains(segment)) {
                continue;
            }
            ModuleDependency dépendance = lireDépendance(segment);
            if (dépendance != null) {
                if (dépendance instanceof ModuleDependency.MavenDependency maven
                        && INTERPOLATION.matcher(maven.version()).find()) {
                    avertissements.add("module " + nom + " : version interpolée non"
                            + " résolue (" + maven.version() + ") — déclarez la valeur"
                            + " dans gradle.properties, ext ou le catalogue de"
                            + " versions ; la coordonnée passe telle quelle");
                }
                dépendances.add(dépendance);
            } else {
                avertissements.add("module " + nom + " : dépendance non reconnue, "
                        + "ignorée : " + segment);
            }
        }
        return dépendances;
    }

    private ModuleDependency lireDépendance(String segment) {
        Matcher projet = DÉPENDANCE_PROJET.matcher(segment);
        if (projet.matches()) {
            return new ModuleDependency.ProjectDependency(projet.group(2),
                    portée(projet.group(1)));
        }
        Matcher chaîne = DÉPENDANCE_CHAÎNE.matcher(segment);
        if (chaîne.matches()) {
            String[] parties = chaîne.group(2).split(":");
            if (parties.length == 3) {
                return new ModuleDependency.MavenDependency(parties[0], parties[1],
                        parties[2], portée(chaîne.group(1)));
            }
        }
        return null;
    }

    private static DependencyScope portée(String nomGradle) {
        return switch (nomGradle) {
            case "api" -> DependencyScope.API;
            case "compileOnly" -> DependencyScope.COMPILE_ONLY;
            case "runtimeOnly" -> DependencyScope.RUNTIME_ONLY;
            default -> DependencyScope.IMPLEMENTATION;
        };
    }

    private static int premierNombre(Map<String, Integer> nombres, int défaut,
            String... clés) {
        for (String clé : clés) {
            Integer valeur = nombres.get(clé);
            if (valeur != null) {
                return valeur;
            }
        }
        return défaut;
    }

    private static Path premierExistant(Path répertoire, String... noms) {
        for (String nom : noms) {
            Path candidat = répertoire.resolve(nom);
            if (Files.isRegularFile(candidat)) {
                return candidat;
            }
        }
        return null;
    }

    /**
     * Normalise un script en SEGMENTS analysables (correctifs F-2, F-5, F-8) :
     * une instruction par segment, les blocs ouvrant une accolade à eux seuls.
     *
     * <p>L'état suit les chaînes (simples, doubles, triples, avec échappements) :
     * une accolade DANS une chaîne — une interpolation {@code "${v}"} — n'ouvre
     * ni ne ferme rien, les dépendances qui suivent ne disparaissent plus (F-2).
     * Les commentaires {@code //} et bloc sont retirés avant analyse : aucun
     * avertissement parasite sur du commentaire (F-8). Une instruction continue
     * sur la ligne suivante quand ses parenthèses sont ouvertes ou qu'elle
     * s'achève sur une virgule ou un opérateur : un {@code include} multi-lignes
     * devient UN segment (F-5).</p>
     *
     * @param fichier le script Groovy ou KTS.
     * @return les segments, dans l'ordre du script.
     * @throws ModelException si la lecture échoue.
     */
    private static List<String> segments(Path fichier) {
        String texte;
        try {
            texte = Files.readString(fichier);
        } catch (IOException e) {
            throw new ModelException("Lecture impossible de " + fichier
                    + " : " + e.getMessage(), e);
        }
        List<String> segments = new ArrayList<>();
        StringBuilder courant = new StringBuilder();
        int parenthèses = 0;
        char quote = 0;
        boolean triple = false;
        boolean échappement = false;
        boolean commentaireLigne = false;
        boolean commentaireBloc = false;
        for (int i = 0; i < texte.length(); i++) {
            char caractère = texte.charAt(i);
            if (quote == 0 && !commentaireBloc) {
                if (commentaireLigne) {
                    if (caractère == '\n') {
                        commentaireLigne = false;
                    }
                    continue;
                }
                if (caractère == '/' && i + 1 < texte.length()
                        && texte.charAt(i + 1) == '/') {
                    commentaireLigne = true;
                    i++;
                    continue;
                }
                if (caractère == '/' && i + 1 < texte.length()
                        && texte.charAt(i + 1) == '*') {
                    commentaireBloc = true;
                    i++;
                    continue;
                }
            }
            if (commentaireBloc) {
                if (caractère == '*' && i + 1 < texte.length()
                        && texte.charAt(i + 1) == '/') {
                    commentaireBloc = false;
                    i++;
                }
                continue;
            }
            // Chaînes (ouvertes puis fermées) : une accolade DANS une chaîne
            // (interpolation "${v}") n'ouvre ni ne ferme rien (F-2).
            if (quote != 0) {
                if (échappement) {
                    échappement = false;
                } else if (caractère == '\\') {
                    échappement = true;
                } else if (caractère == quote) {
                    if (!triple) {
                        quote = 0;
                    } else if (i + 2 < texte.length() && texte.charAt(i + 1) == quote
                            && texte.charAt(i + 2) == quote) {
                        courant.append(caractère)
                                .append(texte.charAt(i + 1))
                                .append(texte.charAt(i + 2));
                        i += 2;
                        quote = 0;
                        triple = false;
                        continue;
                    }
                }
                if (caractère != '\r') {
                    courant.append(caractère);
                }
                continue;
            }
            if (caractère == '\'' || caractère == '"') {
                triple = i + 2 < texte.length() && texte.charAt(i + 1) == caractère
                        && texte.charAt(i + 2) == caractère;
                courant.append(caractère);
                if (triple) {
                    courant.append(texte.charAt(i + 1)).append(texte.charAt(i + 2));
                    i += 2;
                }
                quote = caractère;
                continue;
            }
            switch (caractère) {
                case '{', '}' -> {
                    flushSegment(segments, courant);
                    segments.add(String.valueOf(caractère));
                    parenthèses = 0;
                }
                case ';' -> {
                    flushSegment(segments, courant);
                    parenthèses = 0;
                }
                case '(' -> {
                    parenthèses++;
                    courant.append(caractère);
                }
                case ')' -> {
                    parenthèses = Math.max(0, parenthèses - 1);
                    courant.append(caractère);
                }
                case '\r' -> {
                    // avalé : le saut de ligne qui suit porte la décision
                }
                case '\n' -> {
                    String amorce = courant.toString().trim();
                    if (parenthèses > 0 || amorce.endsWith(",")
                            || amorce.endsWith(".") || amorce.endsWith("+")) {
                        courant.append(' ');
                    } else {
                        flushSegment(segments, courant);
                    }
                }
                default -> courant.append(caractère);
            }
        }
        flushSegment(segments, courant);
        return segments;
    }

    /** Termine le segment courant (vide : aucun segment émis). */
    private static void flushSegment(List<String> segments, StringBuilder courant) {
        String segment = courant.toString().trim();
        courant.setLength(0);
        if (!segment.isEmpty()) {
            segments.add(segment);
        }
    }

    /**
     * Les segments enfants d'un bloc nommé : après chaque ouverture
     * {@code nom {}}, jusqu'à l'accolade correspondante.
     *
     * @param segments   les segments du script (ou d'un bloc parent).
     * @param nom        nom du bloc ({@code plugins}, {@code repositories},
     *                   {@code dependencies}, {@code android},
     *                   {@code dependencyResolutionManagement}…).
     * @param directOnly {@code true} : enfants directs uniquement (les
     *                   dépendances d'un sous-bloc ne deviennent pas des
     *                   dépendances du module) ; {@code false} : tous les
     *                   descendants à plat (les affectations de defaultConfig
     *                   ou de compileOptions se lisent dans le bloc android).
     *                   Les accolades structurelles des sous-blocs restent
     *                   dans le résultat : une extraction imbriquée peut
     *                   redemander un bloc par nom dans la liste.
     * @return les enfants, dans l'ordre du script ; vide si le bloc est absent.
     */
    private static List<String> blockSegments(List<String> segments, String nom,
                                              boolean directOnly) {
        List<String> enfants = new ArrayList<>();
        for (int i = 0; i < segments.size() - 1; i++) {
            if (!matchesOpener(segments.get(i), nom)
                    || !segments.get(i + 1).equals("{")) {
                continue;
            }
            int profondeur = 1;
            for (int j = i + 2; j < segments.size(); j++) {
                String enfant = segments.get(j);
                if (enfant.equals("}")) {
                    if (--profondeur == 0) {
                        break;
                    }
                    enfants.add(enfant);
                    continue;
                }
                if (enfant.equals("{")) {
                    profondeur++;
                    enfants.add(enfant);
                    continue;
                }
                if (!directOnly || profondeur == 1) {
                    enfants.add(enfant);
                }
            }
        }
        return enfants;
    }

    /**
     * Un segment ouvre-t-il le bloc nommé : {@code nom} exact, ou
     * {@code nom(…)} (forme KTS avec parenthèses d'appel).
     */
    private static boolean matchesOpener(String segment, String nom) {
        return segment.equals(nom) || segment.startsWith(nom + "(");
    }
}

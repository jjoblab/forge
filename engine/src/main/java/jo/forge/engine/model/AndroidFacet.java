package jo.forge.engine.model;

import java.util.List;
import java.util.Map;

/**
 * Facette Android d'un module ({@link ModuleType#APPLICATION} ou
 * {@link ModuleType#ANDROID_LIBRARY}) : chemins Android et paramètres de
 * plate-forme.
 *
 * <p>Les chemins sont relatifs à la racine du module (répertoire portant son
 * nom sous la racine du projet). La signature « debug » est générée par le
 * moteur à la première utilisation (clé dédiée sous {@code .forge/debug-key},
 * jamais un mot de passe en clair — la signature de production reste une
 * évolution documentée dans {@code docs/limites-et-suite.md}).</p>
 *
 * <p><b>Génération de code</b> (v0.2.18) : {@link BuildFeatures#buildConfig()}
 * déclenche la tâche {@code generateBuildConfig} (constantes
 * {@code DEBUG}/{@code APPLICATION_ID}/{@code VERSION_CODE}… + les
 * {@link #buildConfigFields()} du projet — sémantique AGP), et
 * {@link BuildFeatures#viewBinding()} la tâche {@code generateViewBinding}
 * (une classe {@code <Layout>Binding} par layout). Les deux sont DÉSACTIVÉS
 * par défaut — la position d'AGP 8 : un projet qui n'a pas demandé la
 * génération n'obtient pas de classes surprises, et l'import Gradle porte
 * l'opt-in depuis le bloc {@code buildFeatures} du script.</p>
 *
 * <p><b>Marqueurs de manifeste</b> (v0.2.18) : {@link #manifestPlaceholders()}
 * porte les substitutions {@code ${clef}} opérées sur le manifeste fusionné —
 * {@code applicationId} est toujours fourni (valant
 * {@link #applicationId()} ou, à défaut, {@link #namespace()}) : les
 * bibliothèques AndroidX en dépendent (autorisés du provider d'
 * {@code androidx.startup}, permission
 * {@code ${applicationId}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION} de core).</p>
 *
 * @param manifest       chemin du manifeste Android du module.
 * @param resourceDirs   répertoires de ressources (fusionnés dans l'ordre).
 * @param assetDirs      répertoires d'assets (fusionnés dans l'ordre).
 * @param minSdk         niveau d'API minimal du module.
 * @param targetSdk      niveau d'API cible du module.
 * @param applicationId  identifiant d'application (suffixe de package), si
 *                       différent du namespace.
 * @param namespace      espace de noms Java du module (package des classes R
 *                       et BuildConfig).
 * @param versionCode    code de version de l'application (défaut 1).
 * @param versionName    nom de version de l'application (défaut « 1.0 »).
 * @param buildFeatures  génération de code demandée (BuildConfig,
 *                       ViewBinding, Compose déclaré) — désactivée par défaut.
 * @param buildConfigFields champs personnalisés de la classe BuildConfig
 *                       (expression Java verbatim, sémantique AGP).
 * @param manifestPlaceholders substitutions ${clef} du manifeste fusionné.
 * @param resValues     ressources générées {@code resValue 'type', 'nom',
 *                      'valeur'} (constat F4) — sémantique AGP : elles deviennent
 *                      des entrées {@code values} du R (ex. R.string.app_name).
 * @param release       la variante RELEASE du bloc {@code buildTypes.release}
 *                      (chantier 7) : {@link ReleaseBuildType#NONE} quand le
 *                      script n'en déclare pas — la chaîne release prend alors
 *                      les défauts d'AGP (pas de minification, clé de débogage
 *                      avec AVERTISSEMENT).
 * @param compileSdk    niveau d'API de COMPILATION du bloc {@code compileSdk}
 *                      (chantier 8) : c'est lui que le contrat de l'espace de
 *                      travail rapporte champ pour champ à
 *                      {@code ContractAndroidEngine} de lspjava ; 0 : inconnu
 *                      (le défaut historique vaut targetSdk).
 * @param nonTransitiveRClass classe R NON TRANSITIVE (chantier 8,
 *                      {@code android.nonTransitiveRClass} de
 *                      gradle.properties — défaut AGP 8 : vrai).
 * @param nonFinalResIds identifiants R NON FINAUX (chantier 8,
 *                      {@code android.nonFinalResIds} — défaut AGP 8 : vrai).
 */
public record AndroidFacet(String manifest, List<String> resourceDirs,
                           List<String> assetDirs, int minSdk, int targetSdk,
                           String applicationId, String namespace,
                           int versionCode, String versionName,
                           BuildFeatures buildFeatures,
                           List<BuildConfigField> buildConfigFields,
                           Map<String, String> manifestPlaceholders,
                           List<ResValue> resValues,
                           ReleaseBuildType release,
                           int compileSdk, boolean nonTransitiveRClass,
                           boolean nonFinalResIds) {

    /**
     * Génération de code AGP demandée pour ce module (les opt-in, désactivés
     * par défaut — position d'AGP 8).
     *
     * @param buildConfig  générer {@code <namespace>.BuildConfig}.
     * @param viewBinding  générer les classes {@code <Layout>Binding} des layouts.
     * @param compose      Compose DÉCLARÉ dans buildFeatures (constat F4) : la
     *                     SONDE du classpath reste la vérité d'exécution — ce
     *                     drapeau ne fait que cesser de crier « non compris »
     *                     sur un projet Compose honnête.
     */
    public record BuildFeatures(boolean buildConfig, boolean viewBinding,
                                boolean compose) {

        /** L'instance « rien de demandé ». */
        public static final BuildFeatures NONE = new BuildFeatures(false, false,
                false);

        /** Forme historique à deux drapeaux (avant le constat F4). */
        public BuildFeatures(boolean buildConfig, boolean viewBinding) {
            this(buildConfig, viewBinding, false);
        }
    }

    /**
     * Une ressource générée : {@code resValue 'type', 'nom', 'valeur'} du DSL
     * AGP (constat F4) — devient une entrée du {@code values} fusionné, donc
     * du {@code R} (ex. {@code R.string.env}).
     *
     * @param type  type de ressource (string, integer, bool…).
     * @param name  nom de la ressource.
     * @param value valeur BRUTE (AGP ne l'échappe pas — un texte libre entre
     *              guillemets XML à l'écriture).
     */
    public record ResValue(String type, String name, String value) {

        /** Valide et fige la ressource. */
        public ResValue {
            if (type == null || type.isBlank()) {
                throw new ModelException("resValue sans type");
            }
            if (name == null || !name.matches("[a-z][A-Za-z0-9_]*")) {
                throw new ModelException("Nom de ressource resValue invalide : \""
                        + name + "\" (identificateur de ressource attendu)");
            }
            if (value == null) {
                throw new ModelException("resValue " + name + " sans valeur");
            }
        }
    }

    /**
     * Un champ personnalisé de BuildConfig : {@code buildConfigField 'Type',
     * 'NOM', 'valeur'} du DSL AGP — la valeur est l'expression Java écrite
     * telle quelle dans la classe générée (une chaîne reste quotée).
     *
     * @param type  type Java du champ (String, int, boolean…).
     * @param name  nom de la constante.
     * @param value expression Java de la valeur initiale.
     */
    public record BuildConfigField(String type, String name, String value) {

        /**
         * Valide et fige le champ.
         */
        public BuildConfigField {
            if (type == null || type.isBlank()) {
                throw new ModelException("Champ BuildConfig sans type");
            }
            if (name == null || !name.matches("[A-Za-z_][A-Za-z0-9_]*")) {
                throw new ModelException("Nom de champ BuildConfig invalide : \""
                        + name + "\" (identifiant Java attendu)");
            }
            if (value == null || value.isBlank()) {
                throw new ModelException("Champ BuildConfig " + name
                        + " sans valeur");
            }
        }
    }

    /** Code de version par défaut. */
    public static final int DEFAULT_VERSION_CODE = 1;

    /** Nom de version par défaut. */
    public static final String DEFAULT_VERSION_NAME = "1.0";

    /**
     * La variante RELEASE du DSL AGP (chantier 7) : ce que le bloc
     * {@code buildTypes.release} déclare — et ce que la chaîne release en fait.
     *
     * <p>Les mots de passe du magasin NE VIVENT JAMAIS dans le modèle : le
     * {@code signingConfig} porte le FICHIER et l'ALIAS, les mots de passe
     * arrivent au moteur par l'ENVIRONNEMENT du processus (la coquille les
     * demande — {@code FORGE_KEYSTORE_PASSWORD}, {@code FORGE_KEY_PASSWORD}),
     * masqués par le rédacteur de secrets s'ils s'échappent jamais.</p>
     *
     * @param minifyEnabled    {@code minifyEnabled}/{@code isMinifyEnabled} : R8.
     * @param shrinkResources  {@code shrinkResources}/{@code isShrinkResources} :
     *                         la réduction des ressources (limites : le mode
     *                         simplifié du moteur, pas le mode complet de R8).
     * @param proguardFiles    les règles du projet ({@code proguard-rules.pro}).
     * @param signingStoreFile le magasin du signingConfig ({@code storeFile}),
     *                         chemin relatif au module — null : clé de débogage.
     * @param signingKeyAlias  l'alias de clé ({@code keyAlias}).
     * @param buildConfigFields les {@code buildConfigField} de la variante —
     *                         lus, signalés, NON appliqués à la compilation
     *                         (la chaîne release réutilise les classes de la
     *                         variante debug — limite documentée).
     * @param resValues        les {@code resValue} de la variante — appliqués à
     *                         la liaison release (surcouches des valeurs debug).
     */
    public record ReleaseBuildType(boolean minifyEnabled, boolean shrinkResources,
                                   List<String> proguardFiles,
                                   String signingStoreFile, String signingKeyAlias,
                                   List<BuildConfigField> buildConfigFields,
                                   List<ResValue> resValues) {

        /** L'instance « pas de bloc buildTypes.release » — les défauts d'AGP. */
        public static final ReleaseBuildType NONE = new ReleaseBuildType(false,
                false, List.of(), null, null, List.of(), List.of());

        /** Le script DÉCLARE-T-IL un buildTypes.release ? */
        public boolean declared() {
            return this != NONE;
        }

        /** Valide et fige la variante. */
        public ReleaseBuildType {
            proguardFiles = proguardFiles == null ? List.of()
                    : List.copyOf(proguardFiles);
            buildConfigFields = buildConfigFields == null ? List.of()
                    : List.copyOf(buildConfigFields);
            resValues = resValues == null ? List.of() : List.copyOf(resValues);
        }
    }

    /**
     * Constructeur historique à sept champs (v0.2.15) : ni génération de code,
     * ni versions explicites, ni marqueurs — les modèles existants et les
     * tests restent valides.
     *
     * @param manifest      chemin du manifeste Android du module.
     * @param resourceDirs  répertoires de ressources.
     * @param assetDirs     répertoires d'assets.
     * @param minSdk        niveau d'API minimal.
     * @param targetSdk     niveau d'API cible.
     * @param applicationId identifiant d'application (ou null).
     * @param namespace     espace de noms Java du module.
     */
    public AndroidFacet(String manifest, List<String> resourceDirs,
                        List<String> assetDirs, int minSdk, int targetSdk,
                        String applicationId, String namespace) {
        this(manifest, resourceDirs, assetDirs, minSdk, targetSdk,
                applicationId, namespace, DEFAULT_VERSION_CODE,
                DEFAULT_VERSION_NAME, BuildFeatures.NONE, List.of(), Map.of(),
                List.of(), ReleaseBuildType.NONE);
    }

    /**
     * Constructeur historique à douze champs (avant le constat F4) : sans
     * ressources générées.
     *
     * @param manifest      chemin du manifeste Android du module.
     * @param resourceDirs  répertoires de ressources.
     * @param assetDirs     répertoires d'assets.
     * @param minSdk        niveau d'API minimal.
     * @param targetSdk     niveau d'API cible.
     * @param applicationId identifiant d'application (ou null).
     * @param namespace     espace de noms Java du module.
     * @param versionCode   code de version.
     * @param versionName   nom de version.
     * @param buildFeatures génération de code demandée.
     * @param buildConfigFields champs personnalisés de BuildConfig.
     * @param manifestPlaceholders substitutions ${clef} du manifeste.
     */
    public AndroidFacet(String manifest, List<String> resourceDirs,
                        List<String> assetDirs, int minSdk, int targetSdk,
                        String applicationId, String namespace, int versionCode,
                        String versionName, BuildFeatures buildFeatures,
                        List<BuildConfigField> buildConfigFields,
                        Map<String, String> manifestPlaceholders) {
        this(manifest, resourceDirs, assetDirs, minSdk, targetSdk, applicationId,
                namespace, versionCode, versionName, buildFeatures,
                buildConfigFields, manifestPlaceholders, List.of(),
                ReleaseBuildType.NONE);
    }

    /**
     * Constructeur historique à treize champs (avant le chantier 7) : sans
     * variante release — les modèles et les tests existants restent valides.
     *
     * @param manifest      chemin du manifeste Android du module.
     * @param resourceDirs  répertoires de ressources.
     * @param assetDirs     répertoires d'assets.
     * @param minSdk        niveau d'API minimal.
     * @param targetSdk     niveau d'API cible.
     * @param applicationId identifiant d'application (ou null).
     * @param namespace     espace de noms Java.
     * @param versionCode   code de version.
     * @param versionName   nom de version.
     * @param buildFeatures génération de code demandée.
     * @param buildConfigFields champs personnalisés de BuildConfig.
     * @param manifestPlaceholders substitutions ${clef} du manifeste.
     * @param resValues     ressources générées resValue.
     */
    public AndroidFacet(String manifest, List<String> resourceDirs,
                        List<String> assetDirs, int minSdk, int targetSdk,
                        String applicationId, String namespace, int versionCode,
                        String versionName, BuildFeatures buildFeatures,
                        List<BuildConfigField> buildConfigFields,
                        Map<String, String> manifestPlaceholders,
                        List<ResValue> resValues) {
        this(manifest, resourceDirs, assetDirs, minSdk, targetSdk, applicationId,
                namespace, versionCode, versionName, buildFeatures,
                buildConfigFields, manifestPlaceholders, resValues,
                ReleaseBuildType.NONE);
    }

    /**
     * Constructeur historique à quatorze champs (avant le chantier 8) : sans
     * niveau de compilation ni drapeaux R — compileSdk vaut targetSdk (le
     * défaut historique du moteur), les drapeaux R suivent AGP 8.
     *
     * @param manifest      chemin du manifeste Android du module.
     * @param resourceDirs  répertoires de ressources.
     * @param assetDirs     répertoires d'assets.
     * @param minSdk        niveau d'API minimal.
     * @param targetSdk     niveau d'API cible.
     * @param applicationId identifiant d'application (ou null).
     * @param namespace     espace de noms Java.
     * @param versionCode   code de version.
     * @param versionName   nom de version.
     * @param buildFeatures génération de code demandée.
     * @param buildConfigFields champs personnalisés de BuildConfig.
     * @param manifestPlaceholders substitutions ${clef} du manifeste.
     * @param resValues     ressources générées resValue.
     * @param release       la variante release (NONE si absente).
     */
    public AndroidFacet(String manifest, List<String> resourceDirs,
                        List<String> assetDirs, int minSdk, int targetSdk,
                        String applicationId, String namespace, int versionCode,
                        String versionName, BuildFeatures buildFeatures,
                        List<BuildConfigField> buildConfigFields,
                        Map<String, String> manifestPlaceholders,
                        List<ResValue> resValues, ReleaseBuildType release) {
        this(manifest, resourceDirs, assetDirs, minSdk, targetSdk, applicationId,
                namespace, versionCode, versionName, buildFeatures,
                buildConfigFields, manifestPlaceholders, resValues, release,
                targetSdk, true, true);
    }

    /**
     * Valide et fige la facette.
     */
    public AndroidFacet {
        resourceDirs = resourceDirs == null ? List.of() : List.copyOf(resourceDirs);
        assetDirs = assetDirs == null ? List.of() : List.copyOf(assetDirs);
        if (manifest == null || manifest.isBlank()) {
            throw new ModelException("Facette Android sans manifeste");
        }
        if (namespace == null || namespace.isBlank()) {
            throw new ModelException("Facette Android sans espace de noms");
        }
        if (minSdk <= 0) {
            throw new ModelException("minSdk invalide : " + minSdk);
        }
        if (versionCode <= 0) {
            versionCode = DEFAULT_VERSION_CODE;
        }
        if (versionName == null || versionName.isBlank()) {
            versionName = DEFAULT_VERSION_NAME;
        }
        buildFeatures = buildFeatures == null ? BuildFeatures.NONE : buildFeatures;
        buildConfigFields = buildConfigFields == null
                ? List.of() : List.copyOf(buildConfigFields);
        manifestPlaceholders = manifestPlaceholders == null
                ? Map.of() : Map.copyOf(manifestPlaceholders);
        resValues = resValues == null ? List.of() : List.copyOf(resValues);
        release = release == null ? ReleaseBuildType.NONE : release;
        // Chantier 8 : compileSdk inconnu (0 ou négatif) → le défaut
        // historique du moteur — le niveau cible.
        if (compileSdk <= 0) {
            compileSdk = targetSdk;
        }
    }

    /**
     * L'identifiant d'application EFFECTIF : {@link #applicationId()} s'il est
     * déclaré, sinon le namespace (sémantique AGP — c'est la valeur substituée
     * au marqueur {@code ${applicationId}} du manifeste et celle qui identifie
     * l'APK installé).
     *
     * @return l'identifiant d'application.
     */
    public String applicationIdEffective() {
        return applicationId != null && !applicationId.isBlank()
                ? applicationId : namespace;
    }

    /**
     * Les marqueurs de manifeste EFFECTIFS : ceux du projet plus
     * {@code applicationId} (jamais remplaçable — une bibliothèque peut en
     * dépendre, la valeur est l'identifiant effectif).
     *
     * @return la table de substitution des {@code ${clef}}.
     */
    public Map<String, String> markersOfManifest() {
        if (manifestPlaceholders.isEmpty()) {
            return Map.of("applicationId", applicationIdEffective());
        }
        Map<String, String> markers = new java.util.LinkedHashMap<>();
        markers.putAll(manifestPlaceholders);
        markers.put("applicationId", applicationIdEffective());
        return markers;
    }
}

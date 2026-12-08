package jo.forge.api;

import java.util.List;

/**
 * Réponse du moteur à une demande de données Android (protocole 15, trame
 * {@code WORKSPACE_ANDROID_DATA}) : les données du module, CHAMP POUR CHAMP
 * celles de {@code ContractAndroidEngine} de lspjava, plus le
 * {@code android.jar} du moteur et les AAR explosés du classpath.
 *
 * <p>Le pont {@code :forge-bridge} recopie ces champs sans adaptation — tout
 * écart de nom ou de sémantique serait un bug du contrat (lot 1 du plan
 * d'espace de travail, code-lsp historique). {@code dataBinding} est TOUJOURS faux : non pris en charge des
 * deux côtés, le signaler est le contrat (lot 4).</p>
 *
 * @param projectRoot       la racine demandée (renvoyée telle quelle).
 * @param module            le module demandé.
 * @param namespace         l'espace de noms (package des classes R et
 *                          BuildConfig).
 * @param applicationId     l'identifiant d'application EFFECTIF (applicationId
 *                          déclaré, sinon le namespace).
 * @param minSdk            niveau d'API minimal.
 * @param targetSdk         niveau d'API cible.
 * @param compileSdk        niveau d'API de compilation (celui que le moteur
 *                          résout pour android.jar).
 * @param resourceDirs      les répertoires res (chemins absolus, ordre de
 *                          fusion).
 * @param manifest          le manifeste du module (chemin absolu).
 * @param viewBinding       ViewBinding demandé.
 * @param dataBinding       DataBinding demandé — TOUJOURS faux (non pris en
 *                          charge, signalé).
 * @param buildConfig       génération de BuildConfig demandée.
 * @param nonTransitiveRClass classe R non transitive (défaut AGP 8 : vrai).
 * @param nonFinalResIds    identifiants R non finaux (défaut AGP 8 : vrai).
 * @param resValues         les resValue du DSL.
 * @param buildConfigFields les champs personnalisés de BuildConfig.
 * @param androidJar        le android.jar de compilation (chemin absolu) ;
 *                          vide si introuvable (le pont replie sur sa
 *                          propre dérivation).
 * @param aars              les AAR explosés du classpath de compilation.
 */
public record WorkspaceAndroidData(String projectRoot, String module,
                                   String namespace, String applicationId,
                                   int minSdk, int targetSdk, int compileSdk,
                                   List<String> resourceDirs, String manifest,
                                   boolean viewBinding, boolean dataBinding,
                                   boolean buildConfig,
                                   boolean nonTransitiveRClass,
                                   boolean nonFinalResIds,
                                   List<WorkspaceResValue> resValues,
                                   List<WorkspaceBuildConfigField> buildConfigFields,
                                   String androidJar, List<WorkspaceAar> aars) {

    public WorkspaceAndroidData {
        if (projectRoot == null) {
            projectRoot = "";
        }
        module = module == null ? "" : module;
        namespace = namespace == null ? "" : namespace;
        applicationId = applicationId == null ? "" : applicationId;
        resourceDirs = resourceDirs == null ? List.of()
                : List.copyOf(resourceDirs);
        manifest = manifest == null ? "" : manifest;
        resValues = resValues == null ? List.of() : List.copyOf(resValues);
        buildConfigFields = buildConfigFields == null ? List.of()
                : List.copyOf(buildConfigFields);
        androidJar = androidJar == null ? "" : androidJar;
        aars = aars == null ? List.of() : List.copyOf(aars);
    }
}

package jo.forge.api;

import java.util.List;

/**
 * Les racines générées d'UN module après préparation (protocole 15, réponse
 * {@code WORKSPACE_PREPARED}) — chaque racine n'est listée que si elle EXISTE
 * sur disque (jamais un leurre : l'éditeur ajoute à ses sessions des racines
 * réelles).
 *
 * @param module       le nom du module.
 * @param buildConfig  la racine BuildConfig (chemin absolu) ; vide si la
 *                     génération n'est pas demandée ou n'a rien produit.
 * @param viewBinding  la racine ViewBinding ; vide idem.
 * @param ksp          la racine des sources KSP ; vide si aucun processeur.
 * @param hilt         la racine de la réécriture Hilt ({@code Hilt_*}) ; vide
 *                     si Hilt n'est pas actif.
 */
public record WorkspacePreparedModule(String module, String buildConfig,
                                      String viewBinding, String ksp,
                                      String hilt) {

    public WorkspacePreparedModule {
        if (module == null || module.isBlank()) {
            throw new IllegalArgumentException("Nom de module absent");
        }
        buildConfig = buildConfig == null ? "" : buildConfig;
        viewBinding = viewBinding == null ? "" : viewBinding;
        ksp = ksp == null ? "" : ksp;
        hilt = hilt == null ? "" : hilt;
    }

    /** Toutes les racines générées existantes, dans l'ordre du record. */
    public List<String> roots() {
        List<String> all = new java.util.ArrayList<>(4);
        if (!buildConfig.isBlank()) {
            all.add(buildConfig);
        }
        if (!viewBinding.isBlank()) {
            all.add(viewBinding);
        }
        if (!ksp.isBlank()) {
            all.add(ksp);
        }
        if (!hilt.isBlank()) {
            all.add(hilt);
        }
        return List.copyOf(all);
    }
}

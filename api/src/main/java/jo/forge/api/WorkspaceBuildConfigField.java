package jo.forge.api;

/**
 * Un champ personnalisé de BuildConfig, vu par l'éditeur (protocole 15,
 * réponse {@code WORKSPACE_ANDROID_DATA}) — la réplique exacte du champ du
 * modèle du moteur (expression Java verbatim).
 *
 * @param type  type Java du champ (String, int, boolean…).
 * @param name  nom de la constante.
 * @param value expression Java de la valeur initiale.
 */
public record WorkspaceBuildConfigField(String type, String name, String value) {

    public WorkspaceBuildConfigField {
        type = type == null ? "" : type;
        name = name == null ? "" : name;
        value = value == null ? "" : value;
    }
}

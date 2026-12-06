package jo.forge.api;

/**
 * Une ressource générée {@code resValue} du DSL AGP, vue par l'éditeur
 * (protocole 15, réponse {@code WORKSPACE_ANDROID_DATA}) — la réplique
 * exacte de la ressource du modèle du moteur.
 *
 * @param type  type de ressource (string, integer, bool…).
 * @param name  nom de la ressource.
 * @param value valeur brute.
 */
public record WorkspaceResValue(String type, String name, String value) {

    public WorkspaceResValue {
        type = type == null ? "" : type;
        name = name == null ? "" : name;
        value = value == null ? "" : value;
    }
}

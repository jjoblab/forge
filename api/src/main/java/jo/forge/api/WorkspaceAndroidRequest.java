package jo.forge.api;

/**
 * Requête des données Android d'un module (protocole 15, trame
 * {@code WORKSPACE_ANDROID}).
 *
 * <p>La réponse est champ pour champ celle de {@code ContractAndroidEngine} de
 * lspjava — le pont n'adapte rien, il recopie. S'y ajoutent le
 * {@code android.jar} que le moteur utilise (le {@code --android-jar} de
 * lspjava, le {@code --platform} de lspxml) et, pour chaque AAR du classpath,
 * son répertoire explosé, son manifeste, son {@code res/} et son
 * {@code R.txt}.</p>
 *
 * @param projectRoot la racine du projet.
 * @param module      le nom du module (doit porter une facette Android).
 */
public record WorkspaceAndroidRequest(String projectRoot, String module) {

    public WorkspaceAndroidRequest {
        if (projectRoot == null || projectRoot.isBlank()) {
            throw new IllegalArgumentException("Racine du projet absente");
        }
        if (module == null || module.isBlank()) {
            throw new IllegalArgumentException("Module absent");
        }
    }
}

package jo.forge.api;

/**
 * Un AAR du classpath, EXPLOSÉ par le moteur, tel que l'éditeur le consomme
 * (protocole 15, réponse {@code WORKSPACE_ANDROID_DATA}) — le {@code --aar}
 * de lspxml (plateforme, racines res) et les R transitifs du module courant.
 *
 * <p>Les chemins sont absolus et pointent le répertoire d'explosion du moteur
 * ({@code .forge/deps/…} ou le cache partagé) : l'éditeur n'explose RIEN, le
 * moteur a déjà fait le travail (format d'explosion v4 — R.txt compris).</p>
 *
 * @param coordinate la coordonnée Maven de l'AAR.
 * @param directory  le répertoire d'explosion (chemin absolu).
 * @param manifest   le manifeste fusionnable (chemin absolu) ; vide si l'AAR
 *                   n'en porte pas.
 * @param resDirectory le répertoire {@code res/} (chemin absolu) ; vide si
 *                   l'AAR n'a pas de ressources.
 * @param rTxt       le {@code R.txt} de l'AAR (chemin absolu) ; vide si l'AAR
 *                   n'en porte pas.
 */
public record WorkspaceAar(String coordinate, String directory, String manifest,
                           String resDirectory, String rTxt) {

    public WorkspaceAar {
        if (directory == null || directory.isBlank()) {
            throw new IllegalArgumentException("Répertoire d'AAR absent");
        }
        coordinate = coordinate == null ? "" : coordinate;
        manifest = manifest == null ? "" : manifest;
        resDirectory = resDirectory == null ? "" : resDirectory;
        rTxt = rTxt == null ? "" : rTxt;
    }
}

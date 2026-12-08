package jo.forge.api;

/**
 * Une entrée du classpath d'un module telle que le moteur la présente à
 * l'éditeur (protocole 15, réponse {@code WORKSPACE_CLASSPATHS}).
 *
 * <p>Le sha256 est l'empreinte DE CONTENU de l'artefact — le résolveur de
 * lspkotlin l'utilise pour invalider ses caches sans relire les jars (lot 1 du
 * plan d'espace de travail, code-lsp historique). Pour un AAR, {@code explodedDirectory} pointe le répertoire
 * d'explosion du moteur (classes, res, manifeste, R.txt) — le {@code --aar} de
 * lspxml s'y alimente.</p>
 *
 * @param coordinate         la coordonnée Maven (ex.
 *                           {@code androidx.core:core:1.13.1}) ; vide pour une
 *                           entrée sans coordonnée.
 * @param path               le chemin absolu du jar (ou de l'AAR) sur la machine.
 * @param sha256             l'empreinte sha256 du fichier ; vide si inconnue.
 * @param packaging          la nature : {@code jar} ou {@code aar}.
 * @param explodedDirectory  le répertoire d'explosion (AAR seulement) ; null
 *                           pour un jar.
 */
public record WorkspaceClasspathEntry(String coordinate, String path,
                                      String sha256, String packaging,
                                      String explodedDirectory) {

    public WorkspaceClasspathEntry {
        if (path == null || path.isBlank()) {
            throw new IllegalArgumentException("Chemin d'entrée absent");
        }
        coordinate = coordinate == null ? "" : coordinate;
        sha256 = sha256 == null ? "" : sha256;
        packaging = packaging == null || packaging.isBlank() ? "jar" : packaging;
    }

    /** Un AAR ? (parties res/manifeste/R.txt dans {@link #explodedDirectory}). */
    public boolean aar() {
        return "aar".equals(packaging) && explodedDirectory != null;
    }
}

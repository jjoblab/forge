package jo.forge.api;

import java.util.List;

/**
 * Requête d'analyse Kotlin faisant autorité (protocole 15, trame
 * {@code WORKSPACE_ANALYZE_KOTLIN}, chantier 8.4) : la compilation K2
 * incrémentale SANS écriture de sortie, exécutée dans le travailleur chaud.
 *
 * <p>Les CONTENUS NON ENREGISTRÉS ({@code unsaved}) participent à l'analyse :
 * le moteur en fait un calque (les fichiers non modifiés sont partagés par
 * lien matériel, les modifiés reçoivent le contenu donné) — l'éditeur analyse
 * ce qu'il AFFICHE, pas ce qui est sur disque. La version du document
 * ({@code documentVersion}) revient avec les diagnostics : un document qui a
 * bougé entre-temps rend la réponse PÉRIMÉE — le pont la jette (lot 6 du plan
 * d'espace de travail, code-lsp historique).</p>
 *
 * @param projectRoot     la racine du projet.
 * @param module          le module Kotlin à analyser.
 * @param documentVersion la version du document côté éditeur (monotone) ; elle
 *                        revient TELLE QUELLE dans la réponse.
 * @param modified        les fichiers modifiés depuis la dernière analyse
 *                        (chemins absolus) ; vide pour une première analyse.
 * @param removed         les fichiers supprimés depuis la dernière analyse.
 * @param unsaved         les contenus non enregistrés : paires
 *                        (chemin absolu, contenu) ; l'analyse les utilise à la
 *                        place du disque.
 */
public record WorkspaceAnalyzeKotlin(String projectRoot, String module,
                                     long documentVersion,
                                     List<String> modified, List<String> removed,
                                     List<UnsavedContent> unsaved) {

    /**
     * Un contenu non enregistré : le contenu EN MÉMOIRE d'un fichier, à la
     * place de ce qui est sur disque.
     *
     * @param path    le chemin absolu du fichier.
     * @param content le contenu non enregistré.
     */
    public record UnsavedContent(String path, String content) {

        public UnsavedContent {
            if (path == null || path.isBlank()) {
                throw new IllegalArgumentException("Chemin de contenu absent");
            }
            content = content == null ? "" : content;
        }
    }

    public WorkspaceAnalyzeKotlin {
        if (projectRoot == null || projectRoot.isBlank()) {
            throw new IllegalArgumentException("Racine du projet absente");
        }
        if (module == null || module.isBlank()) {
            throw new IllegalArgumentException("Module absent");
        }
        modified = modified == null ? List.of() : List.copyOf(modified);
        removed = removed == null ? List.of() : List.copyOf(removed);
        unsaved = unsaved == null ? List.of() : List.copyOf(unsaved);
    }
}

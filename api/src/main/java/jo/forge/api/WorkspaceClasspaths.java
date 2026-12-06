package jo.forge.api;

import java.util.List;

/**
 * Réponse du moteur à une demande de classpath (protocole 15, trame
 * {@code WORKSPACE_CLASSPATHS}) : les entrées ORDONNÉES d'un module pour une
 * portée — l'ordre est celui de la résolution (le classpath effectif), jamais
 * un ordre d'affichage.
 *
 * @param projectRoot la racine demandée (renvoyée telle quelle).
 * @param module      le module demandé.
 * @param scope       la portée demandée ({@code compile}, {@code test},
 *                    {@code ksp}, {@code processors}).
 * @param entries     les entrées ordonnées ; VIDE si la résolution n'a pas
 *                    encore tourné (le pont demande alors
 *                    {@code WORKSPACE_PREPARE} d'abord — jamais une erreur).
 * @param resolved    la résolution a-t-elle déjà tourné pour ce module (les
 *                    fichiers de classpath existent) ?
 */
public record WorkspaceClasspaths(String projectRoot, String module,
                                  String scope,
                                  List<WorkspaceClasspathEntry> entries,
                                  boolean resolved) {

    public WorkspaceClasspaths {
        if (projectRoot == null) {
            projectRoot = "";
        }
        module = module == null ? "" : module;
        scope = scope == null ? WorkspaceClasspathRequest.SCOPE_COMPILE : scope;
        entries = entries == null ? List.of() : List.copyOf(entries);
    }
}

package jo.forge.api;

import java.util.List;

/**
 * Réponse du moteur à une ouverture d'espace de travail (protocole 15, trame
 * {@code WORKSPACE_MODEL}) : le modèle complet VU PAR L'ÉDITEUR.
 *
 * <p>Les écarts d'import ({@code importGaps}) sont les constructions Gradle non
 * comprises signalées par le rapport d'import — le pont les relaie comme
 * diagnostics d'information sur {@code build.gradle(.kts)} (lot 1 du plan
 * d'espace de travail — code-lsp historique : « Écarts d'import (constructions ignorées) »). Les entrées INFO
 * du chargeur ne sont pas des écarts : elles ne listent pas.</p>
 *
 * @param projectRoot            la racine demandée (renvoyée telle quelle).
 * @param modules                les modules du projet ; jamais nul.
 * @param importGaps             les avertissements d'import (constructions non
 *                               comprises) ; vide pour un projet sans écart.
 * @param kotlinCompilerAvailable le compilateur Kotlin est-il présent (composant
 *                               livré) — le pont en déduit si
 *                               {@code analyzeKotlin} peut répondre.
 * @param kotlinCompilerVersion  la version du compilateur Kotlin livré (ex.
 *                               {@code 2.2.10}) ; vide si absent.
 */
public record WorkspaceModel(String projectRoot, List<WorkspaceModule> modules,
                             List<String> importGaps,
                             boolean kotlinCompilerAvailable,
                             String kotlinCompilerVersion) {

    public WorkspaceModel {
        if (projectRoot == null) {
            projectRoot = "";
        }
        modules = modules == null ? List.of() : List.copyOf(modules);
        importGaps = importGaps == null ? List.of() : List.copyOf(importGaps);
        kotlinCompilerVersion = kotlinCompilerVersion == null
                ? "" : kotlinCompilerVersion;
    }
}

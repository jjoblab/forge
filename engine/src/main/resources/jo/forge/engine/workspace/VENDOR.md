# Vendoring — `workspace-model.schema.json`

Le schéma JSON du **contrat d'espace de travail** (`workspace-model`,
version 1.0.0) est la propriété du dépôt `jjoblab/forge-lsp` (décision D4
de son prompt de mission : le schéma appartient à forge-lsp, Forge en
vendore une copie).

- **Origine** : `jjoblab/forge-lsp`, fichier `schemas/workspace-model.schema.json`,
  dépôt frère, même propriétaire, Apache-2.0.
- **Version du contrat** : 1.0.0 (champ `schemaVersion` du schéma).
- **SHA-256 de la copie** :
  `a652c160b229dff3d2f81c1e831e3a7608436a4d69ee342ba8af65ec1f66598a`
- **Date de la copie** : 2026-12-08 (lot I-B — Forge émet le modèle).

## Pourquoi une copie, pas une dépendance

Le chantier « émission du modèle » (partie I-B) remplace le protocole 15 :
Forge ne parle PLUS à un pont — il ÉCRIT `.forge/workspace.json`, un
fichier neutre que n'importe quel consommateur (serveurs LSP de forge-lsp,
outils) relit. Le contrat est le FICHIER de schéma : aucune classe, aucun
artefact de forge-lsp n'est référencé par Forge (critère d'acceptation
I-B). La conformité est VÉRIFIÉE par le test `WorkspaceModelFileTest`
(validation du JSON émis contre CE schéma, bibliothèque de validation en
portée de TEST seulement) et l'empreinte par `SchemaVendoreTest` (le test
échoue si le fichier ne correspond plus à l'empreinte ci-dessus).

## Mise à jour

1. Copier la nouvelle version depuis `jjoblab/forge-lsp` (même chemin).
2. Mettre à jour le SHA-256 ci-dessus et la version du contrat.
3. `SchemaVendoreTest` doit rester vert (empreinte) ;
   `WorkspaceModelFileTest` doit être adapté si le contrat CHANGE
   (nouveaux champs, champs retirés — jamais silencieusement).

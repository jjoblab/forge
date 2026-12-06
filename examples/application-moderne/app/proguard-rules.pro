# Règles du projet (chantier 7) : les règles CONSOMMATEUR des AAR (Hilt, Room,
# Compose) sont extraites et fusionnées par le moteur — ici, seules les règles
# PROPRES au projet vivent.

# Les modèles de données sérialisés gardent leurs champs.
-keep class demo.app.data.** { *; }
-keep class demo.core.** { *; }

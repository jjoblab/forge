package demo.core

import kotlinx.serialization.Serializable

/**
 * Le profil sérialisable de l'exemple : le plugin compilateur génère
 * [Profile.serializer] — sans lui, la classe compilerait puis échouerait à
 * l'exécution (l'ancien refus honnête de l'import, chantier 10).
 */
@Serializable
data class Profile(
    val name: String,
    val level: Int,
    val tags: List<String> = emptyList(),
) {
    companion object
}

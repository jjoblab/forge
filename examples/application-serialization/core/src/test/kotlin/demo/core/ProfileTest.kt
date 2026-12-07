package demo.core

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * L'aller-retour JSON du chantier 10 : encoder puis décoder rend l'original —
 * le sérialiseur GÉNÉRÉ par le plugin compilateur (le test échouerait sans
 * lui : serializer() n'existerait pas).
 */
class ProfileTest {

    @Test
    fun roundTripKeepsTheProfile() {
        val profile = Profile("Forge", level = 10, tags = listOf("kotlin", "serialization"))
        val text = Json.encodeToString(profile)
        val back = Json.decodeFromString<Profile>(text)
        assertEquals(profile, back, "l'aller-retour JSON rend l'original")
    }

    @Test
    fun jsonIsStable() {
        val profile = Profile("Forge", level = 10, tags = listOf("kotlin"))
        assertEquals(
            """{"name":"Forge","level":10,"tags":["kotlin"]}""",
            Json.encodeToString(profile),
            "le JSON généré est le format canonique de kotlinx.serialization",
        )
    }
}

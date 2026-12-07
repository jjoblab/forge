package demo.serialization

import android.app.Activity
import android.os.Bundle
import android.widget.TextView
import demo.core.Profile
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Activité principale de l'exemple : elle encode puis décode un profil — le
 * code généré par le plugin compilateur serialization (chantier 10) fait le
 * travail, à l'écran.
 */
class MainActivity : Activity() {

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val profile = Profile(
            "Forge",
            level = 10,
            tags = listOf("kotlin", "serialization"),
        )
        val text = Json.encodeToString(profile)
        val back = Json.decodeFromString<Profile>(text)
        setContentView(
            TextView(this).apply {
                text = "$text\n\u2192 $back\n\u00e9gaux : ${profile == back}"
            },
        )
    }
}

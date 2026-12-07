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
        // La locale ne s'appelle pas « text » : dans le apply { } ci-dessous,
        // une locale « text » MASQUERAIT la propriété du récepteur TextView
        // (« val cannot be reassigned ») — le piège classique de apply.
        val encoded = Json.encodeToString(profile)
        val back = Json.decodeFromString<Profile>(encoded)
        setContentView(
            TextView(this).apply {
                text = "$encoded\n\u2192 $back\n\u00e9gaux : ${profile == back}"
            },
        )
    }
}

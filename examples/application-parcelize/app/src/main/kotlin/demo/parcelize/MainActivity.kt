package demo.parcelize

import android.app.Activity
import android.os.Bundle
import android.os.Parcel
import android.os.Parcelable
import android.widget.TextView
import kotlinx.parcelize.Parcelize

/**
 * Le score parcellable de l'exemple : le plugin compilateur parcelize génère
 * [writeToParcel] et [CREATOR] (chantier 10) — sans lui, la classe ne
 * compilerait pas (l'ancien refus honnête de l'import).
 */
@Parcelize
data class Score(
    val player: String,
    val points: Int,
    val bonus: Boolean = false,
) : Parcelable

/**
 * Activité principale de l'exemple : elle écrit puis relit un [Parcel] — le
 * code GÉNÉRÉ par le plugin fait le travail, à l'écran (la validation à
 * l'exécution du chantier 10, sur l'appareil).
 */
class MainActivity : Activity() {

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val score = Score("Forge", points = 42, bonus = true)
        val parcel = Parcel.obtain()
        val relue: Score
        try {
            parcel.writeParcelable(score, 0)
            parcel.setDataPosition(0)
            @Suppress("DEPRECATION")
            relue = requireNotNull(
                parcel.readParcelable(Score::class.java.classLoader),
            ) { "le Parcel relu est vide" }
        } finally {
            parcel.recycle()
        }
        setContentView(
            TextView(this).apply {
                text = "$score\n\u2192 $relue\n\u00e9gaux : ${score == relue}"
            },
        )
    }
}

package demo.app

import android.app.Activity
import android.os.Bundle
import android.widget.TextView
import demo.core.Greetings

/**
 * Activité principale de l'exemple Android KOTLIN : le R.java généré par aapt2
 * participe à la compilation jointe, le Java du module « core » est référencé
 * depuis le Kotlin, et une classe Java du même module rend la visite.
 */
class MainActivity : Activity() {

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val message = Tools.tagline(Greetings.app(), getString(R.string.app_name))
        val words = Verifier.words(message)
        val view = TextView(this)
        view.text = "$message ($words mots)"
        setContentView(view)
    }
}

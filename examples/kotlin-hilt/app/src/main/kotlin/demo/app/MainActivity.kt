package demo.app

import androidx.activity.ComponentActivity
import android.os.Bundle
import android.widget.TextView
import dagger.hilt.android.AndroidEntryPoint
import demo.di.Greeter
import javax.inject.Inject

/**
 * L'activité : @Inject reçoit le Greeter fourni par le @Provides de :di —
 * sans la permutation de superclasse (app:rewriteHilt), l'application
 * compilerait et l'injection n'arriverait JAMAIS : c'est la promesse tenue
 * de D-29, pas un @Inject silencieusement nul.
 */
@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    @Inject lateinit var greeter: Greeter

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val view = TextView(this)
        view.text = greeter.greet()
        setContentView(view)
    }
}

package demo.app

import android.app.Activity
import android.os.Bundle
import android.widget.TextView

/**
 * Activité de l'exemple : la classe AppDatabase de :db n'existe QUE parce
 * que KSP a généré AppDatabase_Impl à la tâche db:kspKotlin — la compilation
 * Kotlin de l'application la traverse sans le savoir, le DEX l'embarque.
 */
class MainActivity : Activity() {

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        // La référence des TYPES générés : la classe générée est là.
        val base: Class<demo.db.AppDatabase> = demo.db.AppDatabase::class.java
        val view = TextView(this)
        view.text = "Base prête : ${base.simpleName}"
        setContentView(view)
    }
}

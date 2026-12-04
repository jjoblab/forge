package demo.app

import android.app.Application
import dagger.hilt.android.HiltAndroidApp

/**
 * L'application : sa base Hilt_App est GÉNÉRÉE par KSP, sa superclasse est
 * permutée par la tâche app:rewriteHilt (D-29) — Application devient
 * Hilt_App, qui porte le gestionnaire de composant.
 */
@HiltAndroidApp
class App : Application()

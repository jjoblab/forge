package demo.di

import androidx.activity.ComponentActivity
import android.os.Bundle
import dagger.hilt.android.AndroidEntryPoint

/**
 * L'activité de la BIBLIOTHÈQUE : son point d'entrée Hilt est réécrit dans
 * la COPIE de la sortie de compilation (di:rewriteHilt) — Hilt_LibraryActivity
 * est générée par KSP, sa superclasse est permutée par le MOTEUR (D-29),
 * ComponentActivity est l'exigence de Hilt pour les activités.
 */
@AndroidEntryPoint
class LibraryActivity : ComponentActivity() {

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
    }
}

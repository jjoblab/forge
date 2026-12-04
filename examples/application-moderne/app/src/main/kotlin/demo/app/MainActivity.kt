package demo.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import demo.core.Formats
import demo.data.User
import demo.di.DaggerAppComponent

/**
 * Activité Compose de l'application : construit le graphe Dagger, lit la base
 * Room et affiche les utilisateurs — la pile moderne de bout en bout.
 */
class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val component = DaggerAppComponent.builder()
            .context(applicationContext)
            .build()
        val dao = component.userDao()
        if (dao.all().isEmpty()) {
            dao.insert(User(1, "Forge"))
            dao.insert(User(2, "Room"))
            dao.insert(User(3, "Dagger"))
            dao.insert(User(4, "Compose"))
        }
        val lines = UsersView.lines(dao.all())
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(Formats.title(getString(R.string.app_name)))
                        for (line in lines) {
                            Text(line)
                        }
                    }
                }
            }
        }
    }
}

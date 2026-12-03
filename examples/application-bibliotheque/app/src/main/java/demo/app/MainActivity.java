package demo.app;

import android.app.Activity;
import android.os.Bundle;
import android.widget.TextView;
import demo.ui.BuildConfig;
import demo.ui.UiTools;

/**
 * Activité principale de l'exemple : elle consomme la bibliothèque Android
 * {@code ui} — l'objet KOTLIN de la bibliothèque compose le message, la
 * constante {@code LIBRARY_NAME} du BuildConfig de la bibliothèque signe la
 * provenance, et la chaîne vient des ressources de l'application (R.java
 * généré par aapt2).
 */
public final class MainActivity extends Activity {

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        String message = UiTools.INSTANCE.message(getString(R.string.app_name));
        TextView view = new TextView(this);
        view.setText(message + " (" + BuildConfig.LIBRARY_NAME + ")");
        setContentView(view);
    }
}

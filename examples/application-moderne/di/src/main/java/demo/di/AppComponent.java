package demo.di;

import android.content.Context;

import javax.inject.Singleton;

import dagger.BindsInstance;
import dagger.Component;
import demo.data.UserDao;

/** Le composant de l'application — le processeur génère DaggerAppComponent. */
@Singleton
@Component(modules = {AppModule.class})
public interface AppComponent {

    @Component.Builder
    interface Builder {

        @BindsInstance
        Builder context(Context context);

        AppComponent build();
    }

    UserDao userDao();
}

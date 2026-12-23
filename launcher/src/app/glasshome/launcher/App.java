package app.glasshome.launcher;

import android.app.Application;

/** Before anything else in each of Home's processes: is this a Fire TV? */
public final class App extends Application {
    @Override public void onCreate() {
        super.onCreate();
        FireTv.start(this);
    }
}

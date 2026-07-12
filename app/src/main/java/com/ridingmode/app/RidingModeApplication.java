package com.ridingmode.app;

import android.app.Application;

public final class RidingModeApplication extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        DebugCrashStore.install(this);
    }
}

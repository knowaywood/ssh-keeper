package io.sshkeeper.mobile;

// The standalone javac test build has no Gradle-generated BuildConfig.
final class BuildConfig {
    static final boolean IS_X86_64 = false;
}

// Robolectric exercises the Android UI and foreground service without loading the JNI runtime.
abstract class TauriActivity extends android.app.Activity {
    public void onWebViewCreate(android.webkit.WebView web) {}
}

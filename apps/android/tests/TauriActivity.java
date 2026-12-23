package io.sshkeeper.mobile;

// Robolectric exercises the Android UI and foreground service without loading the JNI runtime.
abstract class TauriActivity extends android.app.Activity {
    public void onWebViewCreate(android.webkit.WebView web) {}
}

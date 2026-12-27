package io.sshkeeper.mobile;

import android.content.Context;
import android.content.SharedPreferences;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.webkit.WebView;
import org.json.JSONException;
import org.json.JSONObject;

/** Zoom the terminal grid itself, keeping page scale and the native controls fixed. */
final class TerminalWebView extends WebView {
    static final int MIN_FONT = 4, MAX_FONT = 40, DEFAULT_FONT = 12;
    private final SharedPreferences settings;
    static final String FONT_KEY = "terminalFontPx";
    private final int touchSlop;
    private boolean pinching;
    private float initialSpan;
    private int initialFont, font;

    static int fontSize(SharedPreferences settings) {
        // Keep the global size from the style preview and older four-preset builds.
        int fallback = settings.contains("font") ? 11 + 2 * settings.getInt("font", 1) : DEFAULT_FONT;
        int size = settings.getInt(FONT_KEY, fallback);
        if (settings.contains("terminalStyle")) {
            try { size = new JSONObject(settings.getString("terminalStyle", "{}")).optInt("size", size); }
            catch (JSONException ignored) {}
            settings.edit().putInt(FONT_KEY, clamp(size)).remove("terminalStyle").apply();
        }
        return clamp(size);
    }

    private static int clamp(int value) {
        return Math.max(MIN_FONT, Math.min(MAX_FONT, value));
    }

    TerminalWebView(Context context, SharedPreferences settings) {
        super(context);
        this.settings = settings;
        font = fontSize(settings);
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        android.webkit.WebSettings web = getSettings();
        web.setJavaScriptEnabled(true);
        web.setAllowFileAccess(false);
        web.setAllowContentAccess(false);
        web.setBlockNetworkLoads(true);
        web.setSupportZoom(false);
        web.setMinimumFontSize(MIN_FONT);
        web.setMinimumLogicalFontSize(MIN_FONT);
        web.setTextZoom(100);
    }

    int fontSize() { return font; }

    private void applyFont(int size) {
        size = clamp(size);
        if (size == font) return;
        font = size;
        showFont();
    }

    void showFont() {
        evaluateJavascript("window.setTerminalFont?.(" + font + ")", null);
    }

    private void saveFont() {
        if (font != fontSize(settings)) settings.edit().putInt(FONT_KEY, font).apply();
    }

    void stepFont(int delta) {
        applyFont(font + delta);
        saveFont();
    }

    private static float span(MotionEvent event, int a, int b) {
        return (float) Math.hypot(event.getX(b) - event.getX(a), event.getY(b) - event.getY(a));
    }

    private void beginPinch(float distance) {
        initialFont = font;
        initialSpan = distance;
    }

    private void scale(float distance) {
        if (initialSpan < touchSlop) {
            beginPinch(distance);
            return;
        }
        if (font == initialFont && Math.abs(distance - initialSpan) < touchSlop) return;
        float target = initialFont * distance / initialSpan;
        // Keep a small gap between the thresholds for stepping up and down.
        if (Math.abs(target - font) >= 0.65f) applyFont(Math.round(target));
        // At either limit allow reversing direction without undoing excess travel.
        if (target <= MIN_FONT || target >= MAX_FONT) beginPinch(distance);
    }

    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) pinching = false;
        if (action == MotionEvent.ACTION_POINTER_DOWN && event.getPointerCount() == 2) {
            // Cancel the WebView's first-finger scroll/long press, then own the
            // entire gesture until the last finger lifts, including staggered lifts.
            if (!pinching) {
                MotionEvent cancel = MotionEvent.obtain(event);
                cancel.setAction(MotionEvent.ACTION_CANCEL);
                super.dispatchTouchEvent(cancel);
                cancel.recycle();
            }
            pinching = true;
            beginPinch(span(event, 0, 1));
            return true;
        }
        if (!pinching) return super.dispatchTouchEvent(event);
        if (action == MotionEvent.ACTION_MOVE && event.getPointerCount() == 2) {
            scale(span(event, 0, 1));
        } else if (action == MotionEvent.ACTION_POINTER_UP && event.getPointerCount() == 3) {
            int lifted = event.getActionIndex();
            beginPinch(span(event, lifted == 0 ? 1 : 0, lifted == 2 ? 1 : 2));
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            saveFont();
            pinching = false;
        }
        return true;
    }
}

package io.sshkeeper.mobile;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.*;
import android.graphics.drawable.*;
import android.graphics.drawable.shapes.PathShape;
import android.text.TextUtils;
import android.view.*;
import android.widget.*;
import androidx.core.graphics.PathParser;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Function;

/** Native shell controls stay outside the terminal's scrollback and input surface. */
final class TerminalControls {
    private static final String BACK = "M14.5 5L7.5 12L14.5 19";
    private static final String FILES = "M3 7V6Q3 4 5 4H9L12 7H19Q21 7 21 9V18Q21 20 19 20H5Q3 20 3 18ZM3 10H21";
    private static final String PORTS = "M3 8H20L16 4M21 16H4L8 20";
    private static final String POWER = "M12 3V11M6.5 6.5A8 8 0 1 0 17.5 6.5";
    private static final String KEYBOARD = "M4 5H20Q22 5 22 7V17Q22 19 20 19H4Q2 19 2 17V7Q2 5 4 5Z"
        + "M6 9h.1M10 9h.1M14 9h.1M18 9h.1M6 12h.1M10 12h.1M14 12h.1M18 12h.1M8 15.4H16";

    private final Context context;
    private final LinearLayout root;
    static final int PANEL = 0xff101927;
    private static final int text = 0xffecf2fc, muted = 0xffa2b1c6, accent = 0xff89baff,
        edge = 0xff233044, key = 0xff1e2b3e, danger = 0xffff8991, connected = 0xff4bdfac;
    private final TextView title, detail;
    private final HorizontalScrollView tabs;
    private final LinearLayout strip, keys;
    private final ImageButton keyboard;
    private final List<ShellService.Tab> shown = new ArrayList<>();

    TerminalControls(LinearLayout root, Runnable hosts, Runnable files, Runnable ports, Runnable disconnect,
                     Runnable toggleKeyboard) {
        this.root = root;
        context = new ContextThemeWrapper(root.getContext(), R.style.KeeperDark);
        root.setBackgroundColor(PANEL);

        LinearLayout bar = row();
        bar.setMinimumHeight(dp(56));
        bar.addView(icon("Hosts", BACK, text, hosts));
        LinearLayout info = new LinearLayout(context);
        info.setOrientation(LinearLayout.VERTICAL);
        title = line(16, text);
        detail = line(12, muted);
        detail.setCompoundDrawablePadding(dp(6));
        info.addView(title);
        info.addView(detail);
        bar.addView(info, new LinearLayout.LayoutParams(0, -2, 1));
        bar.addView(icon("Files", FILES, text, files));
        bar.addView(icon("Ports", PORTS, text, ports));
        bar.addView(icon("Disconnect", POWER, danger, disconnect));
        root.addView(bar);
        strip = row();
        tabs = scroller(strip);
        root.addView(tabs);
        divider();

        keyboard = icon("Keyboard", KEYBOARD, accent, toggleKeyboard);
        keys = row();
    }

    void update(ShellService.Tab tab, List<ShellService.Tab> sessions, Function<ShellService.Tab,String> alias,
                Consumer<ShellService.Tab> select) {
        String name = alias.apply(tab);
        title.setText(name);
        String status = tab.status == null ? "Connecting" : tab.status;
        boolean named = !name.equals(tab.address);
        detail.setText(named && "Connected".equals(status) ? tab.address : status);
        GradientDrawable dot = new GradientDrawable();
        dot.setShape(GradientDrawable.OVAL);
        dot.setSize(dp(7), dp(7));
        dot.setColor(tab.ready ? connected : 0xffe9a23c);
        detail.setCompoundDrawablesWithIntrinsicBounds(dot, null, null, null);
        String description = tab.address + " · " + status;
        detail.setContentDescription(description);
        title.setTooltipText(description);

        if (shown.equals(sessions)) return;
        shown.clear();
        shown.addAll(sessions);
        strip.removeAllViews();
        tabs.setVisibility(sessions.size() > 1 ? View.VISIBLE : View.GONE);
        if (sessions.size() < 2) return;
        for (ShellService.Tab other : sessions) {
            boolean active = other == tab;
            String label = alias.apply(other);
            Button choice = button(label, active ? accent : muted);
            choice.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            choice.setPadding(dp(16), 0, dp(16), 0);
            choice.setMaxWidth(dp(190));
            choice.setTooltipText(other.address);
            choice.setSelected(active);
            GradientDrawable underline = new GradientDrawable();
            underline.setColor(active ? accent : Color.TRANSPARENT);
            LayerDrawable bg = new LayerDrawable(new Drawable[]{underline});
            bg.setLayerGravity(0, Gravity.BOTTOM | Gravity.FILL_HORIZONTAL);
            bg.setLayerHeight(0, dp(2));
            choice.setBackground(ripple(bg));
            strip.addView(choice, -2, dp(40));
            if (active) choice.post(() -> tabs.scrollTo(
                choice.getLeft() + (choice.getWidth() - tabs.getWidth()) / 2, 0));
            else choice.setOnClickListener(v -> select.accept(other));
        }
    }

    void footer(Runnable commands) {
        divider();
        LinearLayout dock = row();
        dock.setPadding(dp(4), dp(2), dp(4), dp(2));
        dock.addView(keyboard);
        dock.addView(icon("Quick commands", "M4 5L11 12L4 19M12 19H21", accent, commands));
        View line = new View(context);
        line.setBackgroundColor(edge);
        dock.addView(line, dp(1), dp(24));
        keys.setPadding(dp(5), 0, dp(5), 0);
        dock.addView(scroller(keys), new LinearLayout.LayoutParams(0, -2, 1));
        root.addView(dock);
    }

    void keyboardVisible(boolean visible) {
        if (keyboard.isSelected() == visible) return;
        keyboard.setBackground(ripple(new ColorDrawable(visible ? key : Color.TRANSPARENT)));
        keyboard.setSelected(visible);
    }

    void shortcut(String name, Runnable send) {
        boolean arrow = "←↑↓→".contains(name);
        Button b = button(name, text);
        b.setTextSize(arrow ? 19 : 13);
        b.setMinWidth(dp(44));
        GradientDrawable cap = new GradientDrawable();
        cap.setColor(key);
        cap.setCornerRadius(dp(7));
        b.setBackground(new InsetDrawable(ripple(cap), dp(3), dp(6), dp(3), dp(6)));
        b.setPadding(dp(10), 0, dp(10), 0);
        b.setOnClickListener(v -> send.run());
        keys.addView(b, -2, dp(48));
    }

    private int dp(int value) { return Math.round(value * context.getResources().getDisplayMetrics().density); }
    private void divider() {
        View line = new View(context);
        line.setBackgroundColor(edge);
        root.addView(line, -1, 1);
    }
    private LinearLayout row() {
        LinearLayout view = new LinearLayout(context);
        view.setGravity(Gravity.CENTER_VERTICAL);
        return view;
    }
    private HorizontalScrollView scroller(View content) {
        HorizontalScrollView view = new HorizontalScrollView(context);
        view.setHorizontalScrollBarEnabled(false);
        view.setOverScrollMode(View.OVER_SCROLL_NEVER);
        view.setHorizontalFadingEdgeEnabled(true);
        view.setFadingEdgeLength(dp(14));
        view.addView(content);
        return view;
    }
    private RippleDrawable ripple(Drawable base) {
        return new RippleDrawable(ColorStateList.valueOf(0x406099eb), base, new ColorDrawable(Color.WHITE));
    }
    private TextView line(int size, int color) {
        TextView view = new TextView(context);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setSingleLine();
        view.setEllipsize(TextUtils.TruncateAt.END);
        if (size > 12) view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return view;
    }
    private Button button(String name, int color) {
        Button b = new Button(context, null, 0);
        b.setGravity(Gravity.CENTER);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        b.setFocusable(true);
        b.setMaxLines(1);
        b.setEllipsize(TextUtils.TruncateAt.END);
        b.setAllCaps(false);
        b.setLetterSpacing(0);
        b.setTextSize(13);
        b.setTextColor(color);
        b.setText(name);
        return b;
    }
    private ImageButton icon(String label, String path, int color, Runnable action) {
        ImageButton b = new ImageButton(context);
        ShapeDrawable vector = new ShapeDrawable(new PathShape(PathParser.createPathFromPathData(path), 24, 24));
        Paint paint = vector.getPaint();
        paint.setAntiAlias(true);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(1.85f);
        paint.setStrokeJoin(Paint.Join.ROUND);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setColor(color);
        vector.setIntrinsicHeight(dp(23));
        vector.setIntrinsicWidth(dp(23));
        b.setImageDrawable(vector);
        b.setPadding(0, 0, 0, 0);
        b.setBackground(ripple(new ColorDrawable(Color.TRANSPARENT)));
        b.setLayoutParams(new LinearLayout.LayoutParams(dp(48), dp(48)));
        b.setContentDescription(label);
        b.setTooltipText(label);
        b.setOnClickListener(v -> action.run());
        return b;
    }
}

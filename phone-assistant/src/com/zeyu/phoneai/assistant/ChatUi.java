package com.zeyu.phoneai.assistant;

import android.app.Activity;
import android.app.Dialog;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

final class ChatUi {
    private final Activity context;
    final boolean dark;
    final int canvas, paper, ink, muted, line, accent, onAccent, tint, danger, onDanger, alert;

    ChatUi(Activity activity) {
        context = activity;
        dark = (activity.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        canvas = dark ? 0xff111415 : 0xfff6f8f9;
        paper = dark ? 0xff1f2425 : 0xffffffff;
        ink = dark ? 0xfff2f6f6 : 0xff16262e;
        muted = dark ? 0xffa4b5ba : 0xff586c76;
        line = dark ? 0xff343b3d : 0xffe0e7e9;
        accent = dark ? 0xff73dfce : 0xff00796f;
        onAccent = dark ? 0xff082f2b : Color.WHITE;
        tint = dark ? 0xff183b37 : 0xffdaf4ed;
        danger = dark ? 0xffffa697 : 0xffc03d38;
        onDanger = dark ? 0xff381413 : Color.WHITE;
        alert = dark ? 0xff412321 : 0xffffece8;
    }

    int dp(int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    void fitWindow(View root) {
        Window window = context.getWindow();
        window.setStatusBarColor(canvas);
        window.setNavigationBarColor(paper);
        int flags = dark ? 0 : View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        if (!dark && Build.VERSION.SDK_INT >= 26) flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        window.getDecorView().setSystemUiVisibility(flags);
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false);
            window.setStatusBarColor(Color.TRANSPARENT);
            window.setNavigationBarColor(Color.TRANSPARENT);
            window.setNavigationBarContrastEnforced(false);
            root.setOnApplyWindowInsetsListener((view, insets) -> {
                android.graphics.Insets bounds = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                view.setPadding(bounds.left, bounds.top, bounds.right, bounds.bottom);
                return insets;
            });
        }
    }

    LinearLayout column() {
        LinearLayout view = new LinearLayout(context);
        view.setOrientation(LinearLayout.VERTICAL);
        return view;
    }

    LinearLayout row() {
        LinearLayout view = new LinearLayout(context);
        view.setGravity(Gravity.CENTER_VERTICAL);
        return view;
    }

    TextView label(String text, int size, int color, boolean strong) {
        TextView view = new TextView(context);
        view.setText(text);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setLetterSpacing(0f);
        if (strong) view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return view;
    }

    GradientDrawable shape(int color, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(radius));
        return shape;
    }

    RippleDrawable ripple(int color, int radius) {
        return new RippleDrawable(ColorStateList.valueOf(dark ? 0x30ffffff : 0x24001c22),
                shape(color, radius), shape(Color.WHITE, radius));
    }

    Drawable icon(int resource, int tint, int size) {
        Drawable icon = context.getDrawable(resource).mutate();
        icon.setTint(tint);
        icon.setBounds(0, 0, dp(size), dp(size));
        return icon;
    }

    void describe(View view, String label) {
        view.setContentDescription(label);
        if (Build.VERSION.SDK_INT >= 26) view.setTooltipText(label);
    }

    ImageButton tool(int icon, String name, View.OnClickListener listener) {
        ImageButton view = new ImageButton(context);
        view.setImageDrawable(icon(icon, ink, 22));
        view.setScaleType(ImageView.ScaleType.FIT_CENTER);
        view.setPadding(dp(13), dp(13), dp(13), dp(13));
        view.setBackground(ripple(Color.TRANSPARENT, 24));
        describe(view, name);
        view.setOnClickListener(listener);
        return view;
    }

    Button button(String name, int icon, int color, int foreground) {
        Button button = new Button(context);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setMinHeight(dp(48));
        button.setMinimumHeight(dp(48));
        button.setPadding(dp(10), 0, dp(10), 0);
        button.setGravity(Gravity.CENTER);
        button.setAllCaps(false);
        button.setLetterSpacing(0);
        button.setStateListAnimator(null);
        button.setTextSize(16);
        button.setTextColor(foreground);
        button.setText(name);
        button.setBackground(ripple(color, 26));
        button.setCompoundDrawablePadding(dp(7));
        if (icon != 0) button.setCompoundDrawablesRelative(icon(icon, foreground, 22), null, null, null);
        return button;
    }

    EditText input(String hint) {
        EditText view = new EditText(context);
        view.setBackground(shape(canvas, 16));
        view.setHint(hint);
        view.setTextColor(ink);
        view.setHintTextColor(muted);
        view.setTextSize(16);
        view.setPadding(dp(14), dp(11), dp(14), dp(11));
        view.setMaxLines(3);
        view.setMinHeight(dp(48));
        return view;
    }

    class Sheet {
        final Dialog dialog = new Dialog(context);
        final LinearLayout content = column();

        Sheet(String title) {
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
            dialog.setCanceledOnTouchOutside(true);
            ScrollView scroller = new ScrollView(context);
            content.setPadding(dp(20), dp(12), dp(20), dp(24));
            LinearLayout bar = row();
            bar.addView(label(title, 20, ink, true), new LinearLayout.LayoutParams(0, -2, 1));
            bar.addView(tool(R.drawable.ic_x, "关闭", v -> dialog.dismiss()), dp(48), dp(48));
            content.addView(bar, -1, -2);
            scroller.addView(content);
            dialog.setContentView(scroller);
            Window window = dialog.getWindow();
            window.setBackgroundDrawable(shape(paper, 22));
            window.setGravity(Gravity.BOTTOM);
            window.setDimAmount(.32f);
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }

        void action(int icon, String label, String description, Runnable task) {
            LinearLayout row = row();
            row.setBackground(ripple(Color.TRANSPARENT, 8));
            row.setPadding(0, dp(13), 0, dp(13));
            row.setMinimumHeight(dp(54));
            TextView name = label(label, 16, ink, false);
            name.setCompoundDrawablesRelative(icon(icon, accent, 22), null, null, null);
            name.setCompoundDrawablePadding(dp(14));
            row.addView(name, new LinearLayout.LayoutParams(0, -2, 1));
            ImageView end = new ImageView(context);
            end.setImageDrawable(icon(R.drawable.ic_chevron_right, muted, 18));
            row.addView(end, dp(20), dp(20));
            describe(row, description);
            row.setOnClickListener(v -> { dialog.dismiss(); task.run(); });
            content.addView(row, -1, -2);
        }

        void show() {
            dialog.show();
            dialog.getWindow().setLayout(Math.min(context.getResources().getDisplayMetrics().widthPixels,
                    dp(520)), WindowManager.LayoutParams.WRAP_CONTENT);
        }
    }
}

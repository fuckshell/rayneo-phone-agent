package com.zeyu.phoneai.assistant;

import android.app.Activity;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.TextView;
import java.io.IOException;
import java.io.InputStream;

/** Empty conversation. Only the illustration starts the microphone. */
final class WelcomeView extends ViewGroup {
    private static final String FRAME = "pet/welcome.webp";
    private static final int[] WAVE = {5, 14, 25, 10, 18, 7, 2};
    private final ChatUi ui;
    private final ImageButton listenButton;
    private final TextView greeting;
    private final Paint bars = new Paint(Paint.ANTI_ALIAS_FLAG);

    WelcomeView(Activity context, ChatUi ui, Runnable listen) {
        super(context);
        this.ui = ui;
        bars.setColor(ui.accent);
        bars.setStrokeCap(Paint.Cap.ROUND);
        listenButton = new ImageButton(context) {
            @Override protected void onDraw(Canvas canvas) {
                float unit = getHeight() / 128f;
                float mid = getHeight() * .53f;
                bars.setStrokeWidth(2.8f * unit);
                for (int i = 0; i < WAVE.length; i++) {
                    float dx = (57 + i * 7) * unit;
                    float dy = WAVE[i] * unit / 2f;
                    bars.setAlpha(172 - i * 21);
                    canvas.drawLine(getWidth() / 2f - dx, mid - dy, getWidth() / 2f - dx, mid + dy, bars);
                    canvas.drawLine(getWidth() / 2f + dx, mid - dy, getWidth() / 2f + dx, mid + dy, bars);
                }
                super.onDraw(canvas);
            }
        };
        listenButton.setBackground(ui.ripple(Color.TRANSPARENT, 64));
        listenButton.setPadding(0, 0, 0, 0);
        listenButton.setScaleType(ImageView.ScaleType.FIT_CENTER);
        try (InputStream stream = context.getAssets().open(FRAME)) {
            listenButton.setImageBitmap(BitmapFactory.decodeStream(stream));
        } catch (IOException ignored) { }
        if (listenButton.getDrawable() == null) {
            listenButton.setImageDrawable(ui.icon(R.drawable.ic_mic, ui.accent, 48));
            listenButton.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        }
        ui.describe(listenButton, "开始语音对话");
        listenButton.setOnClickListener(v -> listen.run());
        addView(listenButton);
        greeting = ui.label("今天想聊点什么？", 22, ui.ink, true);
        greeting.setGravity(Gravity.CENTER);
        greeting.setPadding(ui.dp(12), ui.dp(12), ui.dp(12), 0);
        addView(greeting);
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getSize(widthSpec);
        int height = MeasureSpec.getSize(heightSpec);
        greeting.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.AT_MOST),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
        if (height < greeting.getMeasuredHeight() + ui.dp(60)) {
            int empty = MeasureSpec.makeMeasureSpec(0, MeasureSpec.EXACTLY);
            greeting.measure(empty, empty);
        }
        int size = Math.min(ui.dp(128), Math.min(width / 2, height - greeting.getMeasuredHeight()));
        listenButton.measure(MeasureSpec.makeMeasureSpec(size * 2, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(size, MeasureSpec.EXACTLY));
        setMeasuredDimension(width, height);
    }

    @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
        int left = (getWidth() - listenButton.getMeasuredWidth()) / 2;
        int top = (getHeight() - listenButton.getMeasuredHeight() - greeting.getMeasuredHeight()) / 2;
        listenButton.layout(left, top, left + listenButton.getMeasuredWidth(), top + listenButton.getMeasuredHeight());
        left = (getWidth() - greeting.getMeasuredWidth()) / 2;
        top = listenButton.getBottom();
        greeting.layout(left, top, left + greeting.getMeasuredWidth(), top + greeting.getMeasuredHeight());
    }
}

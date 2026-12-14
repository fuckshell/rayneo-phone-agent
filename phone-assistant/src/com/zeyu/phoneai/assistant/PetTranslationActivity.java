package com.zeyu.phoneai.assistant;

import android.app.Activity;
import android.content.ContentValues;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Bundle;
import android.provider.MediaStore;
import android.net.Uri;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Displays the translated screenshot returned by the local Antigravity bridge. */
public final class PetTranslationActivity extends Activity {
    private final ExecutorService executor=Executors.newSingleThreadExecutor();
    private PetBridgeClient client;
    private TextView status;
    private ImageView image;
    private Button save;
    private Button close;
    private boolean destroyed, busy;
    private volatile int generation;
    private Bitmap bitmap;
    private File resultFile;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        resultFile=new File(getCacheDir(), "pet-translated.jpg");
        LinearLayout panel=new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL); panel.setPadding(dp(12), dp(12), dp(12), dp(8));
        panel.setBackgroundColor(0xff1a2233);
        status=new TextView(this); status.setTextColor(0xffa6d8f0); status.setTextSize(15);
        panel.addView(status);
        image=new ImageView(this); image.setAdjustViewBounds(true); image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        image.setContentDescription("中文翻译截图");
        ScrollView scroll=new ScrollView(this); scroll.addView(image);
        panel.addView(scroll, new LinearLayout.LayoutParams(-1,0,1));
        LinearLayout buttons=new LinearLayout(this); buttons.setGravity(Gravity.RIGHT);
        save=new Button(this); save.setText("保存图片"); save.setEnabled(false);
        save.setOnClickListener(v -> saveImage()); buttons.addView(save);
        close=new Button(this); close.setText("取消");
        close.setOnClickListener(v -> { generation++; if (client!=null) client.cancel(); finish(); }); buttons.addView(close);
        panel.addView(buttons); setContentView(panel); sizeWindow(); setFinishOnTouchOutside(false);
        if (state!=null) {
            try { if (!resultFile.isFile()) throw new Exception(); showImage(); }
            catch (Exception error) { status.setText("翻译已中断，请从桌宠菜单重新截图"); close.setText("关闭"); }
        } else { resultFile.delete(); recognize(); }
    }
    private void sizeWindow() {
        WindowManager.LayoutParams p=getWindow().getAttributes();
        p.width=getResources().getDisplayMetrics().widthPixels-dp(16);
        p.height=(int)(getResources().getDisplayMetrics().heightPixels*.88f);
        p.gravity=Gravity.CENTER; getWindow().setAttributes(p);
    }
    @Override public void onConfigurationChanged(android.content.res.Configuration config) { super.onConfigurationChanged(config); sizeWindow(); }
    private void recognize() {
        busy=true; status.setText("Antigravity 正在翻译并绘入原图，请稍候；完成后会显示结果（可随时取消）…");
        int request=++generation; client=new PetBridgeClient(this);
        executor.execute(() -> {
            File source=new File(getCacheDir(), "pet-translation.jpg");
            try {
                byte[] bytes;
                try (FileInputStream in=new FileInputStream(source)) { bytes=PetBridgeClient.read(in,4*1024*1024); }
                finally { source.delete(); }
                byte[] translated=client.translateScreenshot(bytes);
                synchronized (this) {
                    if (destroyed || request!=generation) return;
                    try (FileOutputStream out=new FileOutputStream(resultFile)) { out.write(translated); }
                }
                runOnUiThread(() -> {
                    if (destroyed || request!=generation) return;
                    try { showImage(); } catch (Exception error) { status.setText("翻译图片无法显示，请重新截图"); }
                    busy=false; close.setText("关闭");
                });
            } catch (Exception error) {
                runOnUiThread(() -> {
                    if (destroyed || request!=generation) return;
                    status.setText(error.getMessage()==null ? "截图翻译未完成" : error.getMessage()); busy=false; close.setText("关闭");
                });
            }
        });
    }
    private void showImage() throws Exception {
        Bitmap decoded=BitmapFactory.decodeFile(resultFile.getAbsolutePath());
        if (decoded==null) throw new Exception("无效图片");
        bitmap=decoded; image.setImageBitmap(bitmap); save.setEnabled(true);
        status.setText("中文已绘入原图 · 可上下滚动查看、保存图片"); close.setText("关闭");
    }
    private void saveImage() {
        if (busy || bitmap==null) return;
        if (android.os.Build.VERSION.SDK_INT<29) { status.setText("此系统暂不支持直接保存图片"); return; }
        save.setEnabled(false); busy=true;
        executor.execute(() -> {
            Uri uri=null;
            try {
                ContentValues values=new ContentValues();
                values.put(MediaStore.Images.Media.DISPLAY_NAME,"PhoneAI-翻译-"+System.currentTimeMillis()+".jpg");
                values.put(MediaStore.Images.Media.MIME_TYPE,"image/jpeg");
                values.put(MediaStore.Images.Media.RELATIVE_PATH,"Pictures/PhoneAI");
                values.put(MediaStore.Images.Media.IS_PENDING,1);
                uri=getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,values);
                if (uri==null) throw new Exception();
                try (FileInputStream in=new FileInputStream(resultFile); OutputStream out=getContentResolver().openOutputStream(uri)) {
                    byte[] buffer=new byte[8192]; int n; while ((n=in.read(buffer))!=-1) out.write(buffer,0,n);
                }
                values.clear(); values.put(MediaStore.Images.Media.IS_PENDING,0); getContentResolver().update(uri,values,null,null);
                runOnUiThread(() -> { if (!destroyed) status.setText("已保存到相册 Pictures/PhoneAI"); });
            } catch (Exception error) {
                if (uri!=null) try { getContentResolver().delete(uri,null,null); } catch (RuntimeException ignored) { }
                runOnUiThread(() -> { if (!destroyed) status.setText("图片保存失败，请重试"); });
            } finally { runOnUiThread(() -> { busy=false; if (!destroyed) save.setEnabled(bitmap!=null); }); }
        });
    }
    @Override protected void onDestroy() {
        synchronized (this) { destroyed=true; generation++; }
        if (client!=null) client.cancel(); executor.shutdownNow();
        if (isFinishing()) { resultFile.delete(); new File(getCacheDir(),"pet-translation.jpg").delete(); }
        image.setImageDrawable(null); if (bitmap!=null) bitmap.recycle();
        super.onDestroy();
    }
    private int dp(int value) { return Math.round(value*getResources().getDisplayMetrics().density); }
}

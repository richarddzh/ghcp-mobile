package dev.mobile.relay;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.graphics.SurfaceTexture;
import android.hardware.Camera;
import android.os.Bundle;
import android.view.Gravity;
import android.view.TextureView;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.ReaderException;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class ScanActivity extends Activity implements TextureView.SurfaceTextureListener {
    private final ExecutorService decoder = Executors.newSingleThreadExecutor();
    private TextureView preview;
    private Camera camera;
    private boolean active;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xff10243b);
        preview = new TextureView(this);
        preview.setSurfaceTextureListener(this);
        root.addView(preview);
        TextView hint = new TextView(this);
        hint.setText("将电脑上的完整配对二维码放入画面\n返回可取消");
        hint.setTextSize(16);
        hint.setGravity(Gravity.CENTER);
        hint.setTextColor(0xffffffff);
        hint.setBackgroundColor(0xbb10243b);
        hint.setPadding(16, 32, 16, 70);
        root.addView(hint, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        setContentView(root);
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.CAMERA}, 1);
    }

    @Override public void onRequestPermissionsResult(int code, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(code, permissions, grants);
        if (grants.length == 0 || grants[0] != PackageManager.PERMISSION_GRANTED) fail();
        else start();
    }

    private void fail() {
        Toast.makeText(this, "相机不可用，请检查权限或选择文件配对。", Toast.LENGTH_LONG).show();
        finish();
    }

    private void start() {
        if (!active || camera != null || !preview.isAvailable() ||
                checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return;
        try {
            camera = Camera.open();
            Camera.Parameters params = camera.getParameters();
            Camera.Size size = params.getSupportedPreviewSizes().stream()
                    .min(java.util.Comparator.comparingInt(s -> Math.abs(s.width - 1280) + Math.abs(s.height - 720))).get();
            params.setPreviewSize(size.width, size.height);
            params.setPreviewFormat(ImageFormat.NV21);
            if (params.getSupportedFocusModes().contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE))
                params.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE);
            camera.setParameters(params);
            Camera.CameraInfo info = new Camera.CameraInfo();
            for (int i = 0; i < Camera.getNumberOfCameras(); i++) {
                Camera.getCameraInfo(i, info);
                if (info.facing == Camera.CameraInfo.CAMERA_FACING_BACK) break;
            }
            int rotation = (info.orientation - getWindowManager().getDefaultDisplay().getRotation() * 90 + 360) % 360;
            camera.setDisplayOrientation(rotation);
            float ratio = rotation % 180 == 0 ? (float)size.width / size.height : (float)size.height / size.width;
            int width = Math.min(preview.getRootView().getWidth(), (int)(preview.getRootView().getHeight() * ratio));
            preview.setLayoutParams(new FrameLayout.LayoutParams(width, (int)(width / ratio), Gravity.CENTER));
            camera.setPreviewTexture(preview.getSurfaceTexture());
            camera.startPreview();
            camera.setOneShotPreviewCallback(this::scan);
        } catch (IOException | RuntimeException e) {
            stop();
            fail();
        }
    }

    private void scan(byte[] frame, Camera source) {
        if (source != camera) return;
        Camera.Size size = source.getParameters().getPreviewSize();
        decoder.execute(() -> {
            try {
                PlanarYUVLuminanceSource image = new PlanarYUVLuminanceSource(frame, size.width, size.height,
                        0, 0, size.width, size.height, false);
                String payload = new QRCodeReader().decode(new BinaryBitmap(new HybridBinarizer(image))).getText();
                runOnUiThread(() -> {
                    if (source != camera) return;
                    setResult(RESULT_OK, new Intent().putExtra("pairing", payload));
                    finish();
                });
            } catch (ReaderException notDecoded) {
                runOnUiThread(() -> {
                    if (source == camera) source.setOneShotPreviewCallback(this::scan);
                });
            }
        });
    }

    private void stop() {
        if (camera != null) {
            camera.release();
            camera = null;
        }
    }

    @Override protected void onResume() { super.onResume(); active = true; start(); }
    @Override protected void onPause() { active = false; stop(); super.onPause(); }
    @Override protected void onDestroy() { decoder.shutdownNow(); super.onDestroy(); }
    @Override public void onSurfaceTextureAvailable(SurfaceTexture s, int w, int h) { start(); }
    @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture s) { stop(); return true; }
    @Override public void onSurfaceTextureSizeChanged(SurfaceTexture s, int w, int h) {}
    @Override public void onSurfaceTextureUpdated(SurfaceTexture s) {}
}

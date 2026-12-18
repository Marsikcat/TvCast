package com.neon.tvcast;

import android.app.Activity;
import android.content.Intent;
import android.graphics.ImageFormat;
import android.hardware.Camera;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.TextView;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.ReaderException;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class QrScannerActivity extends Activity implements SurfaceHolder.Callback,
        Camera.PreviewCallback {
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService scanner = Executors.newSingleThreadExecutor();
    private SurfaceHolder surface;
    private FrameLayout root;
    private SurfaceView preview;
    private TextView message;
    private Camera camera;
    private int previewWidth;
    private int previewHeight;
    private boolean resumed;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setStatusBarColor(PhoneUi.BACK);
        getWindow().setNavigationBarColor(PhoneUi.BACK);
        root = new FrameLayout(this);
        root.setBackgroundColor(PhoneUi.BACK);
        preview = new SurfaceView(this);
        preview.getHolder().addCallback(this);
        root.addView(preview, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        root.addView(new ScanGuide(this), new FrameLayout.LayoutParams(-1, -1));
        Button close = PhoneUi.button(this, "Закрыть", false);
        close.setOnClickListener(v -> finish());
        FrameLayout.LayoutParams closePosition = new FrameLayout.LayoutParams(-2, PhoneUi.dp(this, 44),
                Gravity.TOP | Gravity.START);
        closePosition.setMargins(PhoneUi.dp(this, 16), PhoneUi.dp(this, 16), 0, 0);
        root.addView(close, closePosition);
        message = PhoneUi.label(this, "Наведите камеру на QR-код с телевизора",
                16, PhoneUi.TEXT, false);
        message.setBackground(PhoneUi.shape(this, PhoneUi.CARD, 16, PhoneUi.BORDER));
        message.setGravity(Gravity.CENTER);
        int spacing = PhoneUi.dp(this, 16);
        message.setPadding(spacing, spacing, spacing, spacing);
        FrameLayout.LayoutParams caption = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
        caption.setMargins(spacing, 0, spacing, spacing);
        root.addView(message, caption);
        setContentView(root);
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        startCamera();
    }

    @Override protected void onPause() {
        resumed = false;
        stopCamera();
        super.onPause();
    }

    @Override protected void onDestroy() {
        scanner.shutdownNow();
        super.onDestroy();
    }

    @Override public void surfaceCreated(SurfaceHolder holder) {
        surface = holder;
        startCamera();
    }

    @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {}

    @Override public void surfaceDestroyed(SurfaceHolder holder) {
        surface = null;
        stopCamera();
    }

    private void startCamera() {
        if (!resumed || surface == null || camera != null) return;
        Camera.CameraInfo info = new Camera.CameraInfo();
        for (int id = 0; id < Camera.getNumberOfCameras(); id++) {
            Camera.getCameraInfo(id, info);
            if (info.facing != Camera.CameraInfo.CAMERA_FACING_BACK) continue;
            try {
                camera = Camera.open(id);
                Camera.Parameters parameters = camera.getParameters();
                Camera.Size size = previewSize(parameters.getSupportedPreviewSizes());
                parameters.setPreviewSize(size.width, size.height);
                parameters.setPreviewFormat(ImageFormat.NV21);
                List<String> focusModes = parameters.getSupportedFocusModes();
                if (focusModes.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE)) {
                    parameters.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE);
                }
                camera.setParameters(parameters);
                Camera.Size applied = camera.getParameters().getPreviewSize();
                previewWidth = applied.width;
                previewHeight = applied.height;
                int rotation = getWindowManager().getDefaultDisplay().getRotation() * 90;
                int orientation = (info.orientation - rotation + 360) % 360;
                camera.setDisplayOrientation(orientation);
                fitPreview(orientation);
                camera.setPreviewDisplay(surface);
                camera.startPreview();
                camera.setOneShotPreviewCallback(this);
                return;
            } catch (IOException | RuntimeException error) {
                stopCamera();
            }
        }
        message.setText("Камера недоступна. Вернитесь и введите код вручную");
    }

    private void fitPreview(int orientation) {
        boolean rotated = orientation % 180 != 0;
        int width = rotated ? previewHeight : previewWidth;
        int height = rotated ? previewWidth : previewHeight;
        float scale = Math.min((float) root.getWidth() / width, (float) root.getHeight() / height);
        if (scale > 0) preview.setLayoutParams(new FrameLayout.LayoutParams(
                Math.round(width * scale), Math.round(height * scale), Gravity.CENTER));
    }

    private Camera.Size previewSize(List<Camera.Size> sizes) {
        Camera.Size best = sizes.get(0);
        for (Camera.Size size : sizes) {
            if (Math.abs(size.width * size.height - 640 * 480)
                    < Math.abs(best.width * best.height - 640 * 480)) best = size;
        }
        return best;
    }

    @Override public void onPreviewFrame(byte[] frame, Camera source) {
        if (source != camera || frame == null) return;
        int width = previewWidth;
        int height = previewHeight;
        scanner.execute(() -> {
            String payload = readQr(frame, width, height);
            ui.post(() -> {
                if (source != camera) return;
                if (payload != null) {
                    setResult(RESULT_OK, new Intent().putExtra("pairing", payload));
                    finish();
                } else {
                    ui.postDelayed(() -> {
                        if (source == camera) source.setOneShotPreviewCallback(this);
                    }, 110);
                }
            });
        });
    }

    private String readQr(byte[] frame, int width, int height) {
        if (frame.length < width * height) return null;
        PlanarYUVLuminanceSource luminance = new PlanarYUVLuminanceSource(
                frame, width, height, 0, 0, width, height, false);
        try {
            String raw = new QRCodeReader().decode(new BinaryBitmap(new HybridBinarizer(luminance)),
                    Collections.singletonMap(DecodeHintType.TRY_HARDER, Boolean.TRUE)).getText();
            return Pairing.decode(raw) != null ? raw : null;
        } catch (ReaderException error) {
            return null;
        }
    }

    private void stopCamera() {
        ui.removeCallbacksAndMessages(null);
        Camera previous = camera;
        camera = null;
        if (previous != null) previous.release();
    }
}

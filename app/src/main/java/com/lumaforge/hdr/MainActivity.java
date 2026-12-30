package com.lumaforge.hdr;

import android.Manifest;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.ContentValues;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.MediaStore;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;

public class MainActivity extends AppCompatActivity {

    private static final int REQ_NOTIFICATIONS = 1001;
    private static final String CHANNEL_ID = "lumaforge_exports";
    private WebView webView;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        requestNotificationPermissionIfNeeded();
        createNotificationChannel();

        webView = new WebView(this);
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setMediaPlaybackRequiresUserGesture(false);

        webView.setWebViewClient(new WebViewClient());
        webView.addJavascriptInterface(new AndroidBridge(), "AndroidBridge");

        setContentView(webView);
        webView.loadUrl("file:///android_asset/index.html");
    }

    private void requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(
                        this,
                        new String[]{Manifest.permission.POST_NOTIFICATIONS},
                        REQ_NOTIFICATIONS
                );
            }
        }
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID,
                    "Экспорт видео",
                    NotificationManager.IMPORTANCE_DEFAULT
            );
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager != null) {
                manager.createNotificationChannel(channel);
            }
        }
    }
        private class AndroidBridge {
        @JavascriptInterface
        public void saveToGallery(String fileName, String base64Data) {
            runOnUiThread(() -> {
                try {
                    String cleanBase64 = base64Data.contains(",")
                            ? base64Data.substring(base64Data.indexOf(",") + 1)
                            : base64Data;
                    byte[] bytes = Base64.decode(cleanBase64, Base64.DEFAULT);

                    File rawFile = new File(getCacheDir(), "raw_" + fileName);
                    File faststartFile = new File(getCacheDir(), "fast_" + fileName);
                    try (FileOutputStream fos = new FileOutputStream(rawFile)) {
                        fos.write(bytes);
                    }

                    boolean patched = applyMp4Faststart(rawFile, faststartFile);
                    File sourceFile = patched ? faststartFile : rawFile;

                    Uri savedUri = writeToMediaStore(fileName, sourceFile);
                    if (savedUri != null) {
                        showSavedNotification(fileName);
                        Toast.makeText(MainActivity.this, "Сохранено в Галерею: " + fileName, Toast.LENGTH_SHORT).show();
                    } else {
                        Toast.makeText(MainActivity.this, "Не удалось сохранить видео", Toast.LENGTH_SHORT).show();
                    }

                    rawFile.delete();
                    faststartFile.delete();
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, "Ошибка экспорта: " + e.getMessage(), Toast.LENGTH_LONG).show();
                }
            });
        }
    }

    private boolean applyMp4Faststart(File inFile, File outFile) {
        try (FileInputStream fis = new FileInputStream(inFile);
             FileChannel channel = fis.getChannel()) {
            long fileSize = channel.size();
            long pos = 0;
            long moovOffset = -1;
            long moovSize = 0;
            ByteBuffer header = ByteBuffer.allocate(16);

            while (pos + 8 <= fileSize) {
                header.clear();
                channel.position(pos);
                if (channel.read(header) < 8) break;
                header.flip();
                long size = header.getInt() & 0xFFFFFFFFL;
                byte[] typeBytes = new byte[4];
                header.get(typeBytes);
                String type = new String(typeBytes);
                long headerSize = 8;
                if (size == 1 && pos + 16 <= fileSize) {
                    size = header.getLong();
                    headerSize = 16;
                }
                if (size < headerSize || pos + size > fileSize) break;
                if ("moov".equals(type)) {
                    moovOffset = pos;
                    moovSize = size;
                }
                pos += size;
            }

            if (moovOffset <= 0 || moovSize <= 0 || moovSize > 100 * 1024 * 1024) {
                return false;
            }

            byte[] moovBytes = new byte[(int) moovSize];
            channel.position(moovOffset);
            ByteBuffer moovBuf = ByteBuffer.wrap(moovBytes);
            while (moovBuf.hasRemaining()) {
                if (channel.read(moovBuf) <= 0) break;
            }

            try (FileOutputStream fos = new FileOutputStream(outFile)) {
                fos.write(moovBytes);
                byte[] buf = new byte[65536];
                long remaining = moovOffset;
                channel.position(0);
                while (remaining > 0) {
                    int toRead = (int) Math.min(buf.length, remaining);
                    ByteBuffer chunk = ByteBuffer.wrap(buf, 0, toRead);
                    int read = channel.read(chunk);
                    if (read <= 0) break;
                    fos.write(buf, 0, read);
                    remaining -= read;
                }
                long afterMoov = moovOffset + moovSize;
                remaining = fileSize - afterMoov;
                channel.position(afterMoov);
                while (remaining > 0) {
                    int toRead = (int) Math.min(buf.length, remaining);
                    ByteBuffer chunk = ByteBuffer.wrap(buf, 0, toRead);
                    int read = channel.read(chunk);
                    if (read <= 0) break;
                    fos.write(buf, 0, read);
                    remaining -= read;
                }
            }
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private Uri writeToMediaStore(String fileName, File sourceFile) throws IOException {
        ContentValues values = new ContentValues();
        values.put(MediaStore.Video.Media.DISPLAY_NAME, fileName);
        values.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            values.put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/LumaForge");
            values.put(MediaStore.Video.Media.IS_PENDING, 1);
        }

        Uri collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        Uri itemUri = getContentResolver().insert(collection, values);
        if (itemUri == null) return null;

        try (OutputStream out = getContentResolver().openOutputStream(itemUri);
             FileInputStream in = new FileInputStream(sourceFile)) {
            if (out == null) return null;
            byte[] buf = new byte[65536];
            int len;
            while ((len = in.read(buf)) != -1) {
                out.write(buf, 0, len);
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            values.clear();
            values.put(MediaStore.Video.Media.IS_PENDING, 0);
            getContentResolver().update(itemUri, values, null, null);
        }
        return itemUri;
    }

    private void showSavedNotification(String fileName) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        NotificationCompat.Builder builder = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("LumaForge HDR")
                .setContentText("Видео сохранено в Галерею: " + fileName)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setAutoCancel(true);

        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null) {
            manager.notify((int) (System.currentTimeMillis() & 0x7FFFFFFF), builder.build());
        }
    }
}

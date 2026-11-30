package com.lixander.beatwave;

import android.content.ClipData;
import android.content.ContentValues;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;
import android.view.View;
import android.view.WindowManager;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.util.HashMap;
import java.util.UUID;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import com.getcapacitor.BridgeActivity;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

// Reemplaza el MainActivity.java que crea Capacitor (lo hace tools/patch-android.js).
// - El sonido de bienvenida suena al abrir, sin esperar un toque.
// - PANTALLA COMPLETA de verdad: el juego ocupa toda la pantalla (también detrás de la muesca/cámara) y las barras del sistema
//   están ocultas. Si deslizas desde el borde para sacar la barra de estado o los botones de navegación, aparecen ENCIMA del juego
//   un momento y se esconden solas, sin mover ni encoger nada.
public class MainActivity extends BridgeActivity {
    private String lastInsetsJs = null;

    private void sendInsets() {
        if (lastInsetsJs != null) getBridge().getWebView().post(() -> getBridge().getWebView().evaluateJavascript(lastInsetsJs, null));
    }

    @Override
    public void onCreate(Bundle savedInstanceState) {
        registerPlugin(BWNativePlugin.class); // debe ir antes de super.onCreate para que la página lo vea desde el principio
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED, WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED);
        getBridge().getWebView().setLayerType(View.LAYER_TYPE_HARDWARE, null);
        getBridge().getWebView().getSettings().setMediaPlaybackRequiresUserGesture(false);

        if (Build.VERSION.SDK_INT >= 28) { // el juego se dibuja también bajo la muesca / cámara
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.layoutInDisplayCutoutMode = Build.VERSION.SDK_INT >= 30
                ? WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                : WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            getWindow().setAttributes(lp);
        }
        applyRefresh(60);
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(Color.TRANSPARENT);
        if (Build.VERSION.SDK_INT >= 29) getWindow().setNavigationBarContrastEnforced(false);
        findViewById(android.R.id.content).setBackgroundColor(Color.parseColor("#0D0D11"));

        // Le pasamos al juego los márgenes reales de la muesca y las esquinas (en px de CSS) para que no se recorte nada.
        // No se consumen los insets: Capacitor sigue manejando todo lo demás como siempre.
        ViewCompat.setOnApplyWindowInsetsListener(getWindow().getDecorView(), (v, insets) -> {
            Insets b = insets.getInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            float d = getResources().getDisplayMetrics().density;
            lastInsetsJs = "(function(){var s=document.documentElement.style;s.setProperty('--bw-top','" + Math.round(b.top / d) + "px');s.setProperty('--bw-bottom','" + Math.round(b.bottom / d) + "px');s.setProperty('--bw-left','" + Math.round(b.left / d) + "px');s.setProperty('--bw-right','" + Math.round(b.right / d) + "px');})();";
            sendInsets();
            return ViewCompat.onApplyWindowInsets(v, insets);
        });
        for (int ms : new int[]{600, 1800, 4000}) getBridge().getWebView().postDelayed(this::sendInsets, ms); // por si la página aún no había cargado
        hideBars();
    }

    private int wantedHz = 60;

    // Pide a Android una frecuencia de pantalla concreta (60, 90 o 120 Hz). Si el teléfono no la tiene, usa la más cercana que sí tenga.
    void applyRefresh(int hz) {
        wantedHz = hz;
        try {
            if (Build.VERSION.SDK_INT < 23) return;
            android.view.Display d = Build.VERSION.SDK_INT >= 30 ? getDisplay() : getWindowManager().getDefaultDisplay();
            if (d == null) return;
            android.view.Display.Mode cur = d.getMode(), best = null;
            for (android.view.Display.Mode m : d.getSupportedModes()) {
                if (m.getPhysicalWidth() != cur.getPhysicalWidth() || m.getPhysicalHeight() != cur.getPhysicalHeight()) continue;
                if (best == null || Math.abs(m.getRefreshRate() - hz) < Math.abs(best.getRefreshRate() - hz)) best = m;
            }
            if (best == null) best = cur;
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.preferredDisplayModeId = best.getModeId();
            lp.preferredRefreshRate = best.getRefreshRate();
            getWindow().setAttributes(lp);
            if (Build.VERSION.SDK_INT >= 35) { // Android 15 o más: también se lo decimos a las vistas (por reflexión, para compilar con cualquier SDK)
                java.lang.reflect.Method m = View.class.getMethod("setRequestedFrameRate", float.class);
                m.invoke(getWindow().getDecorView(), best.getRefreshRate());
                if (getBridge() != null && getBridge().getWebView() != null) m.invoke(getBridge().getWebView(), best.getRefreshRate());
            }
        } catch (Throwable t) { /* si algo falla, se queda con la frecuencia normal */ }
    }

    // Plugin nativo "BWNative": guardar archivos (imágenes, WAV, JSON, video), compartir con las apps del teléfono y elegir la frecuencia de pantalla.
    // Los archivos grandes llegan en trozos: saveStart -> saveChunk (varias veces) -> saveEnd.
    @CapacitorPlugin(name = "BWNative")
    public static class BWNativePlugin extends Plugin {
        private final HashMap<String, Object[]> open = new HashMap<>(); // id -> {OutputStream, Uri, File, mime, lugar}

        @PluginMethod
        public void saveStart(PluginCall call) {
            try {
                String name = call.getString("name", "BeatWave.bin");
                String mime = call.getString("mime", "application/octet-stream");
                boolean img = mime.startsWith("image/");
                OutputStream os; Uri uri = null; File file = null; String where;
                if (Build.VERSION.SDK_INT >= 29) {
                    ContentValues v = new ContentValues();
                    v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                    v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
                    v.put(MediaStore.MediaColumns.RELATIVE_PATH, (img ? Environment.DIRECTORY_PICTURES : Environment.DIRECTORY_DOWNLOADS) + "/BeatWave");
                    v.put(MediaStore.MediaColumns.IS_PENDING, 1);
                    uri = getContext().getContentResolver().insert(img ? MediaStore.Images.Media.EXTERNAL_CONTENT_URI : MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                    if (uri == null) { call.reject("no se pudo crear el archivo"); return; }
                    os = getContext().getContentResolver().openOutputStream(uri);
                    where = (img ? "Imágenes" : "Descargas") + "/BeatWave";
                } else {
                    File dir = new File(getContext().getExternalFilesDir(null), "BeatWave"); dir.mkdirs();
                    file = new File(dir, name);
                    os = new FileOutputStream(file);
                    where = "Android/data/" + getContext().getPackageName() + "/files/BeatWave";
                }
                if (os == null) { call.reject("no se pudo abrir el archivo"); return; }
                String id = UUID.randomUUID().toString();
                open.put(id, new Object[]{os, uri, file, mime, where});
                JSObject r = new JSObject(); r.put("id", id); call.resolve(r);
            } catch (Throwable e) { call.reject("error: " + e.getMessage()); }
        }

        @PluginMethod
        public void saveChunk(PluginCall call) {
            try {
                Object[] f = open.get(call.getString("id"));
                if (f == null) { call.reject("archivo no abierto"); return; }
                ((OutputStream) f[0]).write(Base64.decode(call.getString("data", ""), Base64.DEFAULT));
                call.resolve();
            } catch (Throwable e) { call.reject("error: " + e.getMessage()); }
        }

        @PluginMethod
        public void saveEnd(PluginCall call) {
            try {
                Object[] f = open.remove(call.getString("id"));
                if (f == null) { call.reject("archivo no abierto"); return; }
                ((OutputStream) f[0]).close();
                Uri uri = (Uri) f[1]; File file = (File) f[2]; String mime = (String) f[3], where = (String) f[4];
                if (uri != null) { ContentValues v = new ContentValues(); v.put(MediaStore.MediaColumns.IS_PENDING, 0); getContext().getContentResolver().update(uri, v, null, null); }
                if (call.getBoolean("share", false)) {
                    final Uri shareUri = uri != null ? uri : androidx.core.content.FileProvider.getUriForFile(getContext(), getContext().getPackageName() + ".fileprovider", file);
                    final String text = call.getString("text", ""), type = mime;
                    getActivity().runOnUiThread(() -> {
                        try {
                            Intent i = new Intent(Intent.ACTION_SEND);
                            i.setType(type);
                            i.putExtra(Intent.EXTRA_STREAM, shareUri);
                            i.putExtra(Intent.EXTRA_TEXT, text);
                            i.setClipData(ClipData.newRawUri("BeatWave", shareUri));
                            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                            Intent ch = Intent.createChooser(i, "Compartir con");
                            ch.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                            getActivity().startActivity(ch);
                        } catch (Throwable e) { /* no hay aplicaciones para compartir */ }
                    });
                }
                JSObject r = new JSObject(); r.put("where", where); call.resolve(r);
            } catch (Throwable e) { call.reject("error: " + e.getMessage()); }
        }

        @PluginMethod
        public void setRefresh(PluginCall call) {
            final int hz = call.getInt("hz", 60);
            getActivity().runOnUiThread(() -> ((MainActivity) getActivity()).applyRefresh(hz));
            call.resolve();
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) { hideBars(); sendInsets(); applyRefresh(wantedHz); }
    }

    private void hideBars() {
        WindowInsetsControllerCompat c = WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        c.setSystemBarsBehavior(WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        c.hide(WindowInsetsCompat.Type.systemBars());
    }
}
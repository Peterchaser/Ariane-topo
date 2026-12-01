package fr.ariane.topo;

import android.Manifest;
import android.app.Activity;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.GeomagneticField;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.provider.MediaStore;
import android.view.KeyEvent;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.window.OnBackInvokedDispatcher;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Hôte natif minimal : l'interface est en HTML/JS (assets/index.html),
 * les capteurs (podomètre, orientation, baromètre) sont lus ici et
 * transmis à la page via window.A.onSensor(...).
 */
public class MainActivity extends Activity implements SensorEventListener {

    private WebView web;
    private SensorManager sm;
    private Sensor stepSensor, rotSensor, pressSensor, accelSensor, gameSensor, magSensor;
    // Cap hybride : gyroscope (rotation de jeu, insensible au métal) + correction lente par la boussole
    private double magHead = Double.NaN, offX = 1, offY = 0, validMagSec = 0;
    private double bMag = 0, bSlow = 0;
    private long lastGameNs = 0;
    private boolean magDisturbed = false;
    private boolean pageReady = false;

    // Orientation courante
    private float heading = 0f, pitch = 0f, headAcc = -1f;
    private int magAccuracy = -1;
    private long lastRotPush = 0;
    // Baromètre lissé
    private double pressure = 0;
    private long lastPressNs = 0;
    // Tenue du téléphone : 0 = en main (haut vers l'avant), 1 = poitrine écran vers l'extérieur, 2 = poitrine écran vers soi
    private static volatile int carry = 0;
    private long lastPressPush = 0;
    // Détection de pas de secours (accéléromètre)
    private double accAvg = 9.81, accSmooth = 9.81, lastPeakT = 0;
    private boolean above = false;
    // Choix de la source des pas : podomètre matériel s'il fonctionne, sinon détection maison
    private long lastStepNs = 0, lastHwWallMs = 0;
    private int hwSteps = 0, accSteps = 0;

    private ValueCallback<Uri[]> fileCb;
    private static final int REQ_FILE = 42, REQ_AR = 43;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setStatusBarColor(0xFF14161A);
        getWindow().setNavigationBarColor(0xFF14161A);

        web = new WebView(this);
        web.setBackgroundColor(0xFF14161A);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        web.addJavascriptInterface(new Bridge(), "Android");
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p) {
                if (fileCb != null) fileCb.onReceiveValue(null);
                fileCb = cb;
                Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                startActivityForResult(Intent.createChooser(i, "Ouvrir une sauvegarde"), REQ_FILE);
                return true;
            }
        });
        web.loadUrl("file:///android_asset/index.html");
        // Android 15 affiche l'appli bord à bord : on décale la page sous la barre d'état et au-dessus de la barre de navigation
        android.widget.FrameLayout root = new android.widget.FrameLayout(this);
        root.setBackgroundColor(0xFF14161A);
        root.addView(web);
        root.setOnApplyWindowInsetsListener((v, in) -> {
            android.graphics.Insets bars = in.getInsets(android.view.WindowInsets.Type.systemBars() | android.view.WindowInsets.Type.displayCutout());
            android.graphics.Insets ime = in.getInsets(android.view.WindowInsets.Type.ime());
            v.setPadding(bars.left, bars.top, bars.right, Math.max(bars.bottom, ime.bottom));
            return android.view.WindowInsets.CONSUMED;
        });
        setContentView(root);

        sm = (SensorManager) getSystemService(SENSOR_SERVICE);
        stepSensor = sm.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR);
        rotSensor = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
        gameSensor = sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR);
        magSensor = sm.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD);
        pressSensor = sm.getDefaultSensor(Sensor.TYPE_PRESSURE);
        accelSensor = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);

        if (checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.ACTIVITY_RECOGNITION}, 1);
        }
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, () -> js("A.back()"));
        }
        registerSensors();
    }

    private void registerSensors() {
        sm.unregisterListener(this);
        if (stepSensor != null && checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) == PackageManager.PERMISSION_GRANTED)
            sm.registerListener(this, stepSensor, SensorManager.SENSOR_DELAY_FASTEST);
        if (rotSensor != null) sm.registerListener(this, rotSensor, SensorManager.SENSOR_DELAY_GAME);
        if (gameSensor != null) sm.registerListener(this, gameSensor, SensorManager.SENSOR_DELAY_GAME);
        if (magSensor != null) sm.registerListener(this, magSensor, SensorManager.SENSOR_DELAY_GAME);
        if (pressSensor != null) sm.registerListener(this, pressSensor, SensorManager.SENSOR_DELAY_UI);
        if (accelSensor != null) sm.registerListener(this, accelSensor, SensorManager.SENSOR_DELAY_GAME);
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        if (code == 9) {
            boolean ok = res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED;
            if (ok && gpsWanted) startGpsNow();
            else if (!ok) js("A.onGpsOff('Autorisation de position refusée : active-la dans Paramètres › Applications › Ariane Topo › Autorisations')");
            return;
        }
        registerSensors();
    }

    // ---------- GPS de comparaison (en extérieur) ----------
    private LocationManager lm;
    private boolean gpsWanted = false;
    private final LocationListener gpsListener = new LocationListener() {
        @Override
        public void onLocationChanged(Location l) {
            GeomagneticField g = new GeomagneticField((float) l.getLatitude(), (float) l.getLongitude(), (float) l.getAltitude(), l.getTime());
            js(String.format(Locale.US, "A.onGps(%.7f,%.7f,%.1f,%.1f,%.2f)", l.getLatitude(), l.getLongitude(),
                    l.getAltitude(), l.hasAccuracy() ? l.getAccuracy() : 99.0, g.getDeclination()));
        }
        @Override public void onProviderEnabled(String p) { }
        @Override public void onProviderDisabled(String p) { js("A.onGpsOff('GPS désactivé dans les réglages du téléphone')"); }
        @Override public void onStatusChanged(String p, int s, Bundle b) { }
    };

    private void startGpsNow() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION}, 9);
            return;
        }
        if (lm == null) lm = (LocationManager) getSystemService(LOCATION_SERVICE);
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000, 0, gpsListener);
        } catch (Exception e) {
            js("A.onGpsOff('GPS indisponible')");
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        if (req == REQ_AR) {
            if (res == RESULT_OK && data != null) {
                String track = data.getStringExtra(ArShotActivity.EXTRA_TRACK);
                js(String.format(Locale.US, "A.onArShot(%.3f,%.1f,%.2f,%.3f,null,%s)",
                        data.getDoubleExtra(ArShotActivity.EXTRA_LEN, 0), data.getDoubleExtra(ArShotActivity.EXTRA_AZ, -1),
                        data.getDoubleExtra(ArShotActivity.EXTRA_PITCH, 0), data.getDoubleExtra(ArShotActivity.EXTRA_SPREAD, 0),
                        track == null ? "null" : track));
            } else if (data != null && data.getStringExtra(ArShotActivity.EXTRA_ERROR) != null) {
                String msg = data.getStringExtra(ArShotActivity.EXTRA_ERROR).replace("\\", "").replace("'", "’");
                js("A.onArShot(null,0,0,0,'" + msg + "')");
            }
            return;
        }
        if (req == REQ_FILE && fileCb != null) {
            Uri[] r = (res == RESULT_OK && data != null && data.getData() != null) ? new Uri[]{data.getData()} : null;
            fileCb.onReceiveValue(r);
            fileCb = null;
        }
    }

    @Override
    protected void onDestroy() {
        sm.unregisterListener(this);
        if (lm != null) lm.removeUpdates(gpsListener);
        super.onDestroy();
    }

    private void js(String code) {
        if (!pageReady) return;
        web.post(() -> web.evaluateJavascript(code, null));
    }

    @Override
    public void onSensorChanged(SensorEvent e) {
        int t = e.sensor.getType();
        if (t == Sensor.TYPE_STEP_DETECTOR) {
            // Podomètre matériel : seulement compté pour comparaison (sur le S25 il est peu fiable)
            hwSteps++;
            js("A.onHw(" + hwSteps + ")");
        } else if (t == Sensor.TYPE_MAGNETIC_FIELD) {
            bMag = Math.sqrt(e.values[0] * e.values[0] + e.values[1] * e.values[1] + e.values[2] * e.values[2]);
            bSlow = bSlow == 0 ? bMag : bSlow * 0.98 + bMag * 0.02;
            // Champ terrestre : 25 à 65 µT. En dehors, ou s'il varie vite, la boussole est perturbée (métal, câbles…)
            magDisturbed = bMag < 25 || bMag > 70 || Math.abs(bMag - bSlow) > 6;
        } else if (t == Sensor.TYPE_ROTATION_VECTOR) {
            float[] R = new float[9];
            SensorManager.getRotationMatrixFromVector(R, e.values);
            double[] hp = axisHeading(R);
            magHead = hp[0];
            if (e.values.length > 4 && e.values[4] > 0) headAcc = (float) Math.toDegrees(e.values[4]);
            if (gameSensor == null) { heading = (float) hp[0]; pitch = (float) hp[1]; pushRot(); }
        } else if (t == Sensor.TYPE_GAME_ROTATION_VECTOR) {
            float[] R = new float[9];
            SensorManager.getRotationMatrixFromVector(R, e.values);
            double[] hp = axisHeading(R);
            double dt = lastGameNs == 0 ? 0 : Math.min(0.2, (e.timestamp - lastGameNs) / 1e9);
            lastGameNs = e.timestamp;
            if (!Double.isNaN(magHead)) {
                double diff = Math.toRadians(magHead - hp[0]);
                double k;
                if (validMagSec < 3) k = Math.min(1, dt / 0.5);          // démarrage : on cale vite le nord
                else if (magDisturbed) k = 0;                             // boussole perturbée : on suit le gyroscope seul
                else k = dt / 45.0;                                       // sinon correction lente de la dérive du gyroscope
                if (!magDisturbed || validMagSec < 3) validMagSec += dt;
                offX = offX * (1 - k) + Math.cos(diff) * k;
                offY = offY * (1 - k) + Math.sin(diff) * k;
            }
            double h = hp[0] + Math.toDegrees(Math.atan2(offY, offX));
            h = ((h % 360) + 360) % 360;
            heading = (float) h;
            pitch = (float) hp[1];
            pushRot();
        } else if (t == Sensor.TYPE_PRESSURE) {
            double p = e.values[0];
            // Lissage temporel (constante ≈ 2 s) : la pression varie avec les courants d'air, la ventilation, les portes
            double dtp = lastPressNs == 0 ? 0 : (e.timestamp - lastPressNs) / 1e9;
            lastPressNs = e.timestamp;
            double a = Math.min(1, dtp / 2.0);
            pressure = pressure == 0 ? p : pressure + (p - pressure) * a;
            long now = System.currentTimeMillis();
            if (now - lastPressPush > 500) {
                lastPressPush = now;
                js(String.format(Locale.US, "A.onPress(%.4f)", pressure));
            }
        } else if (t == Sensor.TYPE_ACCELEROMETER) {
            // Détection de pas par pics d'accélération (lissée, seuil au-dessus de la moyenne, hystérésis)
            double m = Math.sqrt(e.values[0] * e.values[0] + e.values[1] * e.values[1] + e.values[2] * e.values[2]);
            accSmooth = accSmooth * 0.75 + m * 0.25;
            accAvg = accAvg * 0.98 + accSmooth * 0.02;
            double now = e.timestamp / 1e9;
            if (!above && accSmooth > accAvg + 0.7 && now - lastPeakT > 0.28) {
                above = true; lastPeakT = now; accSteps++;
                js("A.onStep(1,'accéléromètre')");
            } else if (above && accSmooth < accAvg + 0.1) {
                above = false;
            }
        }
    }

    /** Cap et inclinaison de l'axe de visée : haut de l'écran (téléphone à plat) ou caméra arrière (téléphone debout). */
    private static double[] axisHeading(float[] R) {
        float yx = R[1], yy = R[4], yz = R[7];
        float zx = -R[2], zy = -R[5], zz = -R[8];
        float vx, vy, vz;
        if (carry == 1) { vx = -zx; vy = -zy; vz = -zz; }        // poitrine, écran vers l'extérieur : l'avant est le côté écran (+Z)
        else if (carry == 2) { vx = zx; vy = zy; vz = zz; }      // poitrine, écran vers soi : l'avant est le dos (−Z)
        else if (Math.abs(yz) < 0.75f) { vx = yx; vy = yy; vz = yz; } else { vx = zx; vy = zy; vz = zz; }
        double h = Math.toDegrees(Math.atan2(vx, vy));
        if (h < 0) h += 360;
        return new double[]{h, Math.toDegrees(Math.asin(Math.max(-1, Math.min(1, vz))))};
    }

    private void pushRot() {
        long now = System.currentTimeMillis();
        if (now - lastRotPush > 100) {
            lastRotPush = now;
            js(String.format(Locale.US, "A.onRot(%.2f,%.2f,%.1f,%d,%b)", heading, pitch, headAcc, magAccuracy, magDisturbed));
        }
    }

    @Override
    public void onAccuracyChanged(Sensor s, int acc) {
        if (s.getType() == Sensor.TYPE_ROTATION_VECTOR) magAccuracy = acc;
    }

    /** Volume − = nouvelle station (utilisable avec des gants, téléphone en poche ou écran noir). */
    @Override
    public boolean onKeyDown(int code, KeyEvent e) {
        if (code == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (e.getRepeatCount() == 0) js("A.hwStation()");
            return true;
        }
        return super.onKeyDown(code, e);
    }

    @Override
    public void onBackPressed() {
        js("A.back()");
    }

    class Bridge {
        @JavascriptInterface
        public void ready() {
            pageReady = true;
            js(String.format(Locale.US, "A.onCaps(%b,%b,%b)", accelSensor != null, rotSensor != null, pressSensor != null));
        }

        @JavascriptInterface
        public void vibrate(int ms) {
            Vibrator v = (Vibrator) getSystemService(VIBRATOR_SERVICE);
            if (v != null) v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE));
        }

        /** Enregistre un fichier dans Téléchargements/ArianeTopo ; renvoie l'URI ou "" en cas d'erreur. */
        @JavascriptInterface
        public String saveFile(String name, String mime, String content) {
            try {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Downloads.DISPLAY_NAME, name);
                cv.put(MediaStore.Downloads.MIME_TYPE, mime);
                cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/ArianeTopo");
                Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                if (uri == null) return "";
                try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                    os.write(content.getBytes(StandardCharsets.UTF_8));
                }
                return uri.toString();
            } catch (Exception ex) {
                return "";
            }
        }

        @JavascriptInterface
        public void share(String uri, String mime) {
            runOnUiThread(() -> {
                Intent i = new Intent(Intent.ACTION_SEND);
                i.setType(mime);
                i.putExtra(Intent.EXTRA_STREAM, Uri.parse(uri));
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivity(Intent.createChooser(i, "Partager la topo"));
            });
        }

        @JavascriptInterface
        public void setCarry(int mode) {
            carry = mode;
        }

        @JavascriptInterface
        public void startArShot(String mode) {
            runOnUiThread(() -> startActivityForResult(new Intent(MainActivity.this, ArShotActivity.class).putExtra(ArShotActivity.EXTRA_MODE, mode), REQ_AR));
        }

        @JavascriptInterface
        public void setGps(boolean on) {
            runOnUiThread(() -> {
                gpsWanted = on;
                if (on) startGpsNow();
                else if (lm != null) lm.removeUpdates(gpsListener);
            });
        }

        @JavascriptInterface
        public void exitApp() {
            runOnUiThread(MainActivity.this::finish);
        }
    }
}

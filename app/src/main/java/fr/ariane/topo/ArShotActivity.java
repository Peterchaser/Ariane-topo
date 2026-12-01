package fr.ariane.topo;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLSurfaceView;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.google.ar.core.ArCoreApk;
import com.google.ar.core.Camera;
import com.google.ar.core.Config;
import com.google.ar.core.Coordinates2d;
import com.google.ar.core.DepthPoint;
import com.google.ar.core.Frame;
import com.google.ar.core.HitResult;
import com.google.ar.core.Plane;
import com.google.ar.core.Point;
import com.google.ar.core.Pose;
import com.google.ar.core.Session;
import com.google.ar.core.Trackable;
import com.google.ar.core.TrackingFailureReason;
import com.google.ar.core.TrackingState;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

/**
 * Visée caméra : depuis la station, on vise le point de la station suivante.
 * ARCore mesure la distance jusqu'au point visé (profondeur + points suivis),
 * la pente vient du repère ARCore (aligné sur la gravité), le cap de la boussole.
 */
public class ArShotActivity extends Activity implements GLSurfaceView.Renderer, SensorEventListener {

    public static final String EXTRA_LEN = "len", EXTRA_AZ = "az", EXTRA_PITCH = "pitch", EXTRA_SPREAD = "spread", EXTRA_ERROR = "error",
            EXTRA_MODE = "mode", EXTRA_TRACK = "track";

    // Mode « marche » : la caméra suit le déplacement du téléphone de la station de départ à la suivante
    private boolean walkMode = true, started = false, lostDuring = false;
    private volatile Pose lastPose = null;
    private volatile boolean lastTracking = false;
    private Pose startPose;
    private double arOffset = 0; // cap boussole − cap ARCore (degrés)
    private final ArrayList<float[]> walkPts = new ArrayList<>();
    private volatile float[] walkNow = null; // {est, nord, haut} depuis le départ
    private volatile boolean tooFar = false;

    private GLSurfaceView glView;
    private Session session;
    private boolean installRequested = false, torch = false, depthOk = false;
    private int camTex = -1, prog, aPos, aTex;
    private final FloatBuffer quad = fb(new float[]{-1, -1, 1, -1, -1, 1, 1, 1});
    private final FloatBuffer quadUv = fb(new float[8]);
    private int viewW = 1, viewH = 1;

    private TextView status, hint, distText, detailText;
    private Reticle reticle;
    private Button okBtn, torchBtn;

    // Mesures récentes (fenêtre glissante) pour une valeur stable
    private static final int WIN = 24;
    private final ArrayList<float[]> recent = new ArrayList<>(); // {distance, pente, temps}
    private long lastUi = 0;

    // Boussole : cap de l'axe de la caméra arrière
    private SensorManager sm;
    private double hx = 0, hy = 0; // moyenne vectorielle du cap
    private boolean hasHead = false;

    private static FloatBuffer fb(float[] a) {
        FloatBuffer b = ByteBuffer.allocateDirect(a.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        b.put(a).position(0);
        return b;
    }

    private int dp(float v) { return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()); }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        glView = new GLSurfaceView(this);
        glView.setPreserveEGLContextOnPause(true);
        glView.setEGLContextClientVersion(2);
        glView.setEGLConfigChooser(8, 8, 8, 8, 16, 0);
        glView.setRenderer(this);
        glView.setRenderMode(GLSurfaceView.RENDERMODE_CONTINUOUSLY);
        root.addView(glView);

        reticle = new Reticle(this);
        root.addView(reticle, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.VERTICAL);
        top.setPadding(dp(16), dp(14), dp(16), dp(14));
        top.setBackgroundColor(0xCC14161A);
        status = label(20, Color.WHITE, true);
        hint = label(14, 0xFFB8BAC0, false);
        top.addView(status);
        top.addView(hint);
        root.addView(top, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));

        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.VERTICAL);
        bottom.setPadding(dp(16), dp(12), dp(16), dp(16));
        bottom.setBackgroundColor(0xCC14161A);
        distText = label(44, 0xFFF2B84B, true);
        distText.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        distText.setGravity(Gravity.CENTER);
        detailText = label(15, Color.WHITE, false);
        detailText.setGravity(Gravity.CENTER);
        bottom.addView(distText);
        bottom.addView(detailText);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(12), 0, 0);
        Button cancel = button("Annuler", 0xFF2A2E36, Color.WHITE);
        torchBtn = button("Lampe", 0xFF2A2E36, Color.WHITE);
        okBtn = button("Valider", 0xFFF2B84B, 0xFF1A1407);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(60), 1);
        lp.setMargins(dp(4), 0, dp(4), 0);
        row.addView(cancel, lp);
        row.addView(torchBtn, lp);
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(0, dp(60), 1.6f);
        lp2.setMargins(dp(4), 0, dp(4), 0);
        row.addView(okBtn, lp2);
        bottom.addView(row);
        root.addView(bottom, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));

        root.setOnApplyWindowInsetsListener((v, in) -> {
            android.graphics.Insets bars = in.getInsets(android.view.WindowInsets.Type.systemBars() | android.view.WindowInsets.Type.displayCutout());
            top.setPadding(dp(16), dp(14) + bars.top, dp(16), dp(14));
            bottom.setPadding(dp(16), dp(12), dp(16), dp(16) + bars.bottom);
            return android.view.WindowInsets.CONSUMED;
        });
        setContentView(root);

        cancel.setOnClickListener(v -> { setResult(RESULT_CANCELED); finish(); });
        torchBtn.setOnClickListener(v -> toggleTorch());
        okBtn.setOnClickListener(v -> validate());
        okBtn.setEnabled(false);
        okBtn.setAlpha(0.45f);

        walkMode = !"aim".equals(getIntent().getStringExtra(EXTRA_MODE));
        status.setText("Démarrage de la caméra…");
        hint.setText(walkMode ? "Tiens le téléphone devant toi, caméra vers l'avant." : "Reste sur la station. Vise un point proche (moins de 5 m) avec le centre de l'écran.");
        if (walkMode) okBtn.setText("Départ");
        distText.setText("—");

        sm = (SensorManager) getSystemService(SENSOR_SERVICE);
    }

    private TextView label(float sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        return t;
    }

    private Button button(String text, int bg, int fg) {
        Button bt = new Button(this);
        bt.setText(text);
        bt.setAllCaps(false);
        bt.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        bt.setTextColor(fg);
        GradientDrawable d = new GradientDrawable();
        d.setColor(bg);
        d.setCornerRadius(dp(14));
        bt.setBackground(d);
        return bt;
    }

    private void fail(String msg) {
        Intent r = new Intent();
        r.putExtra(EXTRA_ERROR, msg);
        setResult(RESULT_CANCELED, r);
        finish();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, 7);
            return;
        }
        if (session == null) {
            try {
                if (ArCoreApk.getInstance().requestInstall(this, !installRequested) == ArCoreApk.InstallStatus.INSTALL_REQUESTED) {
                    installRequested = true;
                    return;
                }
                session = new Session(this);
                Config cfg = new Config(session);
                depthOk = session.isDepthModeSupported(Config.DepthMode.AUTOMATIC);
                cfg.setDepthMode(depthOk ? Config.DepthMode.AUTOMATIC : Config.DepthMode.DISABLED);
                cfg.setPlaneFindingMode(Config.PlaneFindingMode.HORIZONTAL_AND_VERTICAL);
                cfg.setFocusMode(Config.FocusMode.AUTO);
                cfg.setUpdateMode(Config.UpdateMode.LATEST_CAMERA_IMAGE);
                session.configure(cfg);
            } catch (Exception e) {
                fail("ARCore indisponible : " + e.getClass().getSimpleName());
                return;
            }
        }
        try {
            session.resume();
        } catch (Exception e) {
            fail("Caméra indisponible : " + e.getClass().getSimpleName());
            return;
        }
        glView.onResume();
        Sensor rot = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
        if (rot != null) sm.registerListener(this, rot, SensorManager.SENSOR_DELAY_GAME);
    }

    @Override
    protected void onPause() {
        super.onPause();
        sm.unregisterListener(this);
        if (session != null) {
            glView.onPause();
            session.pause();
        }
    }

    @Override
    protected void onDestroy() {
        if (session != null) { session.close(); session = null; }
        super.onDestroy();
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] p, int[] res) {
        if (res.length == 0 || res[0] != PackageManager.PERMISSION_GRANTED) fail("Autorisation caméra refusée");
    }

    private void toggleTorch() {
        if (session == null) return;
        try {
            torch = !torch;
            Config cfg = session.getConfig();
            cfg.setFlashMode(torch ? Config.FlashMode.TORCH : Config.FlashMode.OFF);
            session.configure(cfg);
            torchBtn.setText(torch ? "Lampe ✓" : "Lampe");
        } catch (Exception e) {
            torch = false;
            torchBtn.setText("Lampe ✕");
        }
    }

    // ---------- Boussole ----------
    @Override
    public void onSensorChanged(SensorEvent e) {
        float[] R = new float[9];
        SensorManager.getRotationMatrixFromVector(R, e.values);
        double x = -R[2], y = -R[5]; // axe de la caméra arrière (−Z) projeté à l'horizontale
        double n = Math.hypot(x, y);
        if (n < 0.15) return; // caméra vers le haut ou le bas : cap indéfini
        x /= n; y /= n;
        if (!hasHead) { hx = x; hy = y; hasHead = true; }
        else { hx = hx * 0.85 + x * 0.15; hy = hy * 0.85 + y * 0.15; }
    }

    @Override
    public void onAccuracyChanged(Sensor s, int a) { }

    private double heading() {
        double h = Math.toDegrees(Math.atan2(hx, hy));
        return h < 0 ? h + 360 : h;
    }

    // ---------- Rendu ARCore ----------
    @Override
    public void onSurfaceCreated(GL10 gl, EGLConfig cfg) {
        GLES20.glClearColor(0, 0, 0, 1);
        int[] t = new int[1];
        GLES20.glGenTextures(1, t, 0);
        camTex = t[0];
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, camTex);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        String vs = "attribute vec4 aPos; attribute vec2 aTex; varying vec2 vTex; void main(){ gl_Position = aPos; vTex = aTex; }";
        String fs = "#extension GL_OES_EGL_image_external : require\nprecision mediump float; varying vec2 vTex; uniform samplerExternalOES sTex; void main(){ gl_FragColor = texture2D(sTex, vTex); }";
        prog = GLES20.glCreateProgram();
        GLES20.glAttachShader(prog, shader(GLES20.GL_VERTEX_SHADER, vs));
        GLES20.glAttachShader(prog, shader(GLES20.GL_FRAGMENT_SHADER, fs));
        GLES20.glLinkProgram(prog);
        aPos = GLES20.glGetAttribLocation(prog, "aPos");
        aTex = GLES20.glGetAttribLocation(prog, "aTex");
    }

    private static int shader(int type, String src) {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, src);
        GLES20.glCompileShader(s);
        return s;
    }

    @Override
    public void onSurfaceChanged(GL10 gl, int w, int h) {
        viewW = w; viewH = h;
        GLES20.glViewport(0, 0, w, h);
        if (session != null) session.setDisplayGeometry(getDisplay().getRotation(), w, h);
    }

    @Override
    public void onDrawFrame(GL10 gl) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT | GLES20.GL_DEPTH_BUFFER_BIT);
        if (session == null || camTex < 0) return;
        Frame frame;
        try {
            session.setCameraTextureName(camTex);
            session.setDisplayGeometry(getDisplay().getRotation(), viewW, viewH);
            frame = session.update();
        } catch (Exception e) {
            return;
        }
        if (frame.hasDisplayGeometryChanged()) {
            frame.transformCoordinates2d(Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES, quad,
                    Coordinates2d.TEXTURE_NORMALIZED, quadUv);
        }
        if (frame.getTimestamp() != 0) drawBackground();

        Camera cam = frame.getCamera();
        float[] measure = null;
        String why = null;
        boolean trk = cam.getTrackingState() == TrackingState.TRACKING;
        lastTracking = trk;
        if (trk) {
            lastPose = cam.getPose();
            if (walkMode) walkFrame(lastPose);
            else measure = measureCenter(frame, cam);
        } else {
            why = reason(cam.getTrackingFailureReason());
            if (walkMode && started) lostDuring = true;
        }
        long now = System.currentTimeMillis();
        if (measure != null) {
            recent.add(new float[]{measure[0], measure[1], now});
        }
        while (!recent.isEmpty() && (recent.size() > WIN || now - recent.get(0)[2] > 1500)) recent.remove(0);
        if (now - lastUi > 120) {
            lastUi = now;
            final String whyF = why;
            final boolean tracking = cam.getTrackingState() == TrackingState.TRACKING;
            final boolean hit = measure != null;
            if (walkMode) runOnUiThread(() -> updateWalkUi(tracking, whyF));
            else runOnUiThread(() -> updateUi(tracking, hit, whyF));
        }
    }

    private void drawBackground() {
        GLES20.glDisable(GLES20.GL_DEPTH_TEST);
        GLES20.glDepthMask(false);
        GLES20.glUseProgram(prog);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, camTex);
        quad.position(0);
        quadUv.position(0);
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, quad);
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 0, quadUv);
        GLES20.glEnableVertexAttribArray(aPos);
        GLES20.glEnableVertexAttribArray(aTex);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(aPos);
        GLES20.glDisableVertexAttribArray(aTex);
        GLES20.glDepthMask(true);
    }

    /** Distance et pente du point visé au centre de l'écran, ou null. */
    private float[] measureCenter(Frame frame, Camera cam) {
        List<HitResult> hits = frame.hitTest(viewW / 2f, viewH / 2f);
        HitResult best = null;
        for (HitResult h : hits) {
            Trackable t = h.getTrackable();
            if (t instanceof DepthPoint
                    || (t instanceof Plane && ((Plane) t).isPoseInPolygon(h.getHitPose()))
                    || (t instanceof Point && ((Point) t).getOrientationMode() == Point.OrientationMode.ESTIMATED_SURFACE_NORMAL)) {
                best = h;
                break;
            }
        }
        if (best == null) return null;
        Pose c = cam.getPose(), p = best.getHitPose();
        float dx = p.tx() - c.tx(), dy = p.ty() - c.ty(), dz = p.tz() - c.tz();
        float d = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
        // Sans capteur de profondeur, l'estimation n'est fiable que de près
        tooFar = d > 5.5f;
        if (d < 0.2f || tooFar) return null;
        float pitch = (float) Math.toDegrees(Math.asin(Math.max(-1, Math.min(1, dy / d)))); // axe Y d'ARCore = verticale
        return new float[]{d, pitch};
    }

    private String reason(TrackingFailureReason r) {
        switch (r) {
            case INSUFFICIENT_LIGHT: return "Pas assez de lumière : éclaire la paroi (frontale ou bouton Lampe).";
            case EXCESSIVE_MOTION: return "Bouge plus lentement.";
            case INSUFFICIENT_FEATURES: return "La caméra ne voit pas assez de relief : vise une paroi avec des aspérités.";
            case CAMERA_UNAVAILABLE: return "Caméra occupée par une autre appli.";
            default: return "Déplace doucement le téléphone de gauche à droite pour repérer les parois.";
        }
    }

    private float[] stats() {
        int n = recent.size();
        float[] d = new float[n], p = new float[n];
        for (int i = 0; i < n; i++) { d[i] = recent.get(i)[0]; p[i] = recent.get(i)[1]; }
        Arrays.sort(d);
        Arrays.sort(p);
        float med = d[n / 2], spread = d[(int) (n * 0.85f)] - d[(int) (n * 0.15f)];
        return new float[]{med, p[n / 2], spread, n};
    }

    private void updateUi(boolean tracking, boolean hit, String why) {
        int n = recent.size();
        float[] st0 = n > 0 ? stats() : null;
        // Mesure stable seulement si les dernières valeurs sont resserrées (± 2 % ou ± 3 cm)
        boolean stable = st0 != null && st0[2] <= Math.max(0.06f, 0.04f * st0[0]);
        boolean ready = tracking && n >= 10 && stable;
        if (!tracking) {
            status.setText("Repérage des parois…");
            hint.setText(why);
        } else if (tooFar && n == 0) {
            status.setText("Trop loin pour viser");
            hint.setText("Sans capteur de profondeur, le téléphone ne mesure bien qu'à moins de 5 m. Rapproche-toi, ou utilise la mesure en marchant.");
        } else if (!hit && n == 0) {
            status.setText("Vise la station suivante");
            hint.setText("Le centre de l'écran doit être posé sur une surface : paroi, sol ou repère. Rapproche-toi si c'est trop loin (au-delà de 6 à 8 m, la mesure devient imprécise).");
        } else {
            status.setText(ready ? "Mesure stable : valide quand tu es prêt" : stable ? "Mesure en cours… ne bouge plus" : "Mesure instable");
            hint.setText(stable ? "Garde le centre sur le point visé." : "La distance varie trop : vise une surface avec du relief ou des motifs (pas un mur uni), et éclaire-la.");
        }
        if (n > 0) {
            float[] s = stats();
            distText.setText(String.format(Locale.FRANCE, "%.2f m", s[0]));
            String cap = hasHead ? String.format(Locale.FRANCE, "cap mag. %.0f°", heading()) : "cap —";
            detailText.setText(String.format(Locale.FRANCE, "pente %+.0f° · %s · ±%.2f m", s[1], cap, s[2] / 2));
        } else {
            distText.setText("—");
            detailText.setText(hasHead ? String.format(Locale.FRANCE, "cap mag. %.0f°", heading()) : "");
        }
        reticle.setState(ready ? 2 : hit ? 1 : 0);
        okBtn.setEnabled(ready);
        okBtn.setAlpha(ready ? 1f : 0.45f);
    }

    // ---------- Mode marche ----------
    private static double arYaw(Pose p) {
        float[] z = p.getZAxis();            // la caméra regarde vers −Z
        return Math.toDegrees(Math.atan2(-z[0], z[2]));
    }

    /** Vecteur ARCore (x, y, z) → {est, nord, haut} magnétique, grâce à l'écart mesuré au départ. */
    private float[] toMag(float vx, float vy, float vz) {
        double o = Math.toRadians(arOffset), e = vx, n = -vz;
        return new float[]{(float) (e * Math.cos(o) + n * Math.sin(o)), (float) (-e * Math.sin(o) + n * Math.cos(o)), vy};
    }

    private void walkFrame(Pose p) {
        if (!started) return;
        float[] v = toMag(p.tx() - startPose.tx(), p.ty() - startPose.ty(), p.tz() - startPose.tz());
        walkNow = v;
        float[] last = walkPts.isEmpty() ? new float[]{0, 0, 0} : walkPts.get(walkPts.size() - 1);
        if (Math.hypot(Math.hypot(v[0] - last[0], v[1] - last[1]), v[2] - last[2]) > 0.3) {
            synchronized (walkPts) { walkPts.add(v); }
        }
    }

    private void startWalk() {
        Pose p = lastPose;
        if (p == null || !lastTracking) return;
        float[] z = p.getZAxis();
        if (Math.hypot(z[0], z[2]) < 0.35 || !hasHead) {
            hint.setText("Tiens le téléphone plus droit, caméra vers l'avant, pour caler la direction.");
            return;
        }
        arOffset = heading() - arYaw(p);
        startPose = p;
        synchronized (walkPts) { walkPts.clear(); }
        lostDuring = false;
        started = true;
        okBtn.setText("Arrivée");
    }

    private void updateWalkUi(boolean tracking, String why) {
        if (!started) {
            status.setText(tracking ? "Place-toi sur la station, puis touche Départ" : "Repérage des parois…");
            hint.setText(tracking ? "Tiens le téléphone devant toi, caméra vers l'avant, puis marche normalement jusqu'à la station suivante en gardant la caméra vers l'avant." : why);
            distText.setText("—");
            detailText.setText(hasHead ? String.format(Locale.FRANCE, "cap mag. %.0f°", heading()) : "");
        } else {
            float[] v = walkNow;
            status.setText(tracking ? "Marche jusqu'à la station suivante" : "Suivi perdu !");
            hint.setText(!tracking ? why + " Reviens lentement en arrière, le suivi peut reprendre."
                    : lostDuring ? "Le suivi a été perdu en route : la mesure risque d'être fausse." : "Touche Arrivée une fois sur la station.");
            if (v != null) {
                double h = Math.hypot(v[0], v[1]);
                distText.setText(String.format(Locale.FRANCE, "%.2f m", Math.hypot(h, v[2])));
                double az = (Math.toDegrees(Math.atan2(v[0], v[1])) + 360) % 360;
                detailText.setText(String.format(Locale.FRANCE, "horiz. %.2f m · dénivelé %+.2f m · cap mag. %.0f°", h, v[2], az));
            }
        }
        reticle.setState(tracking ? (started ? 2 : 1) : 0);
        boolean en = tracking && (!started || walkNow != null);
        okBtn.setEnabled(en);
        okBtn.setAlpha(en ? 1f : 0.45f);
    }

    private void finishWalk() {
        float[] v = walkNow;
        if (v == null) return;
        double h = Math.hypot(v[0], v[1]), len = Math.hypot(h, v[2]);
        if (len < 0.2) return;
        StringBuilder sb = new StringBuilder("[[0,0,0]");
        synchronized (walkPts) {
            for (float[] q : walkPts) sb.append(String.format(Locale.US, ",[%.2f,%.2f,%.2f]", q[0], q[1], q[2]));
        }
        sb.append(String.format(Locale.US, ",[%.2f,%.2f,%.2f]]", v[0], v[1], v[2]));
        Intent r = new Intent();
        r.putExtra(EXTRA_LEN, len);
        r.putExtra(EXTRA_PITCH, Math.toDegrees(Math.atan2(v[2], h)));
        r.putExtra(EXTRA_AZ, (Math.toDegrees(Math.atan2(v[0], v[1])) + 360) % 360);
        r.putExtra(EXTRA_SPREAD, lostDuring ? -1.0 : 0.0);
        r.putExtra(EXTRA_TRACK, sb.toString());
        setResult(RESULT_OK, r);
        finish();
    }

    private void validate() {
        if (walkMode) { if (!started) startWalk(); else finishWalk(); return; }
        if (recent.size() < 10) return;
        float[] s = stats();
        Intent r = new Intent();
        r.putExtra(EXTRA_LEN, (double) s[0]);
        r.putExtra(EXTRA_PITCH, (double) s[1]);
        r.putExtra(EXTRA_AZ, hasHead ? heading() : -1.0);
        r.putExtra(EXTRA_SPREAD, (double) s[2]);
        setResult(RESULT_OK, r);
        finish();
    }

    /** Réticule central : gris = rien de visé, ambre = mesure, vert = stable. */
    static class Reticle extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int state = 0;

        Reticle(Context c) { super(c); p.setStyle(Paint.Style.STROKE); }

        void setState(int s) { if (s != state) { state = s; invalidate(); } }

        @Override
        protected void onDraw(Canvas c) {
            float x = getWidth() / 2f, y = getHeight() / 2f, d = getResources().getDisplayMetrics().density;
            int col = state == 2 ? 0xFF6CC68A : state == 1 ? 0xFFF2B84B : 0xCCFFFFFF;
            p.setColor(0x88000000);
            p.setStrokeWidth(6 * d);
            c.drawCircle(x, y, 28 * d, p);
            p.setColor(col);
            p.setStrokeWidth(3 * d);
            c.drawCircle(x, y, 28 * d, p);
            c.drawLine(x - 44 * d, y, x - 12 * d, y, p);
            c.drawLine(x + 12 * d, y, x + 44 * d, y, p);
            c.drawLine(x, y - 44 * d, x, y - 12 * d, p);
            c.drawLine(x, y + 12 * d, x, y + 44 * d, p);
            p.setStyle(Paint.Style.FILL);
            c.drawCircle(x, y, 3 * d, p);
            p.setStyle(Paint.Style.STROKE);
        }
    }
}

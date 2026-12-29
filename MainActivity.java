package com.example.snowspeed;

import android.Manifest;
import android.app.Activity;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.location.*;
import android.os.Bundle;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.*;
import org.json.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;

public class MainActivity extends Activity implements LocationListener {
    private TextView speed, max, status;
    private LocationManager lm;
    private SharedPreferences prefs;
    private float maxKmh, distance;
    private TextView dist, place;
    private Location last, center;
    private TextView sat, times;
    private float liftDistance;
    private long downMs, liftMs, fixTime;
    private int used, visible;
    private boolean fix;

    private final GnssStatus.Callback gnss = new GnssStatus.Callback() {
        @Override public void onSatelliteStatusChanged(GnssStatus g) {
            visible = g.getSatelliteCount();
            used = 0;
            for (int i = 0; i < visible; i++) if (g.usedInFix(i)) used++;
            if (System.currentTimeMillis() - fixTime > 5000) fix = false;
            showSatellites();
        }
    };
    private volatile List<Way> ways = new ArrayList<>();
    private volatile boolean loading;
    private long lastTry;
    private Way lift;
    private final ArrayDeque<Location> history = new ArrayDeque<>();

    static class Way {
        String name;
        boolean isLift, area;
        double[][] pts;
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        lm = (LocationManager) getSystemService(LOCATION_SERVICE);
        prefs = getPreferences(MODE_PRIVATE);
        maxKmh = prefs.getFloat("max", 0);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        sat = text(root, 20);
        showSatellites();
        place = text(root, 40);
        place.setTextColor(0xFFFFFFFF);
        place.setPadding(20, 30, 20, 30);
        showPlace("Траса: --");
        speed = text(root, 110);
        speed.setText("0");
        text(root, 24).setText("км/год");
        max = text(root, 36);
        dist = text(root, 28);
        times = text(root, 20);
        status = text(root, 16);
        Button reset = new Button(this);
        reset.setText("Скинути результати");
        reset.setOnClickListener(v -> { setMax(0); distance = 0; liftDistance = 0; downMs = 0; liftMs = 0; showDistance(); });
        root.addView(reset, new LinearLayout.LayoutParams(-2, -2));
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.addView(root);
        setContentView(scroll);
        setMax(maxKmh);
        distance = prefs.getFloat("dist", 0);
        liftDistance = prefs.getFloat("liftDist", 0);
        downMs = prefs.getLong("downMs", 0);
        liftMs = prefs.getLong("liftMs", 0);
        showDistance();
        try {
            ways = parse(new String(Files.readAllBytes(cache().toPath()), StandardCharsets.UTF_8));
        } catch (Exception ignored) {}
        if (ways.isEmpty()) loadBukovel();
        if (!allowed()) requestPermissions(new String[]{
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION}, 1);
    }

    private TextView text(LinearLayout root, int sp) {
        TextView t = new TextView(this);
        t.setTextSize(sp);
        t.setGravity(Gravity.CENTER);
        root.addView(t);
        return t;
    }

    private boolean allowed() {
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void setMax(float v) {
        maxKmh = v;
        prefs.edit().putFloat("max", v).apply();
        max.setText("Макс: " + Math.round(v));
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!allowed()) {
            status.setText("Дозвольте точне місцезнаходження");
            return;
        }
        status.setText(lm.isProviderEnabled(LocationManager.GPS_PROVIDER)
                ? "Шукаю GPS..." : "Увімкніть геолокацію");
        lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 500, 0, this);
        lm.registerGnssStatusCallback(gnss, new android.os.Handler(getMainLooper()));
    }

    @Override
    protected void onPause() {
        super.onPause();
        lm.removeUpdates(this);
        lm.unregisterGnssStatusCallback(gnss);
        fix = false;
        showSatellites();
        last = null;
        history.clear();
    }

    @Override
    public void onLocationChanged(Location l) {
        boolean good = l.hasSpeed() && l.getAccuracy() <= 25
                && (!l.hasSpeedAccuracy() || l.getSpeedAccuracyMetersPerSecond() <= 2);
        fix = good;
        if (good) fixTime = System.currentTimeMillis();
        showSatellites();
        if (!good) {
            speed.setText("--");
            status.setText("Слабкий сигнал GPS");
            return;
        }
        float kmh = l.getSpeed() * 3.6f;
        if (kmh < 1.5f) kmh = 0;
        speed.setText(String.valueOf(Math.round(kmh)));
        status.setText("GPS ±" + Math.round(l.getAccuracy()) + " м");
        if (ways.isEmpty()) loadBukovel();

        history.add(l);
        while (l.getElapsedRealtimeNanos() - history.peek().getElapsedRealtimeNanos() > 30e9)
            history.remove();
        double climb = l.hasAltitude() && history.peek().hasAltitude()
                ? l.getAltitude() - history.peek().getAltitude() : 0;

        Way nearLift = null, piste = null;
        double bestLift = 35, bestPiste = 40;
        for (Way w : ways) {
            double d = distanceTo(w, l);
            if (w.isLift && d < bestLift) { bestLift = d; nearLift = w; }
            if (!w.isLift && d < bestPiste) { bestPiste = d; piste = w; }
        }

        // на підйомнику: поруч із лінією та набираємо висоту
        if (lift != null && (distanceTo(lift, l) > 50 || climb < -8)) lift = null;
        if (lift == null && nearLift != null && climb > 6 && l.getSpeed() < 12) lift = nearLift;

        if (l.distanceTo(bukovel()) > 8000) showPlace("Ви не в Буковелі");
        else if (lift != null) showPlace("Підйомник " + lift.name);
        else if (piste != null) showPlace("Траса " + piste.name);
        else showPlace(ways.isEmpty() ? "Карта не завантажена" : "Поза трасою");

        boolean goingUp = nearLift != null && climb > 2;
        if (last != null) {
            float step = last.distanceTo(l);
            long dt = (l.getElapsedRealtimeNanos() - last.getElapsedRealtimeNanos()) / 1000000;
            if (dt < 10000 && step < 200) {
                if (lift != null) {
                    liftMs += dt; // разом із зупинками підйомника
                    if (kmh > 0) liftDistance += step;
                } else if (!goingUp && kmh > 0) {
                    downMs += dt;
                    distance += step;
                }
                showDistance();
            }
        }
        if (lift == null && !goingUp && kmh > maxKmh) setMax(kmh);
        last = l;
    }

    private void showDistance() {
        prefs.edit().putFloat("dist", distance).putFloat("liftDist", liftDistance)
                .putLong("downMs", downMs).putLong("liftMs", liftMs).apply();
        dist.setText(String.format("Траса: %.2f км\nПідйомник: %.2f км",
                distance / 1000, liftDistance / 1000));
        times.setText("Час на трасі: " + time(downMs) + "\nЧас на підйомнику: " + time(liftMs));
    }

    private static String time(long ms) {
        long s = ms / 1000;
        return String.format("%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60);
    }

    private void showSatellites() {
        sat.setTextColor(fix ? 0xFF00E676 : 0xFFFF5252);
        sat.setText("● " + (fix ? "GPS є" : "Немає GPS")
                + "  Супутники: " + used + " з " + visible);
    }

    private static Location bukovel() {
        Location l = new Location("preset");
        l.setLatitude(48.365);
        l.setLongitude(24.400);
        return l;
    }

    private void loadBukovel() { load(bukovel()); }

    private void showPlace(String text) {
        int color = text.contains("(легка)") ? 0xFF1565C0
                : text.contains("(середня)") ? 0xFFC62828
                : text.contains("(складна)") ? 0xFF000000 : 0xFF424242;
        place.setBackgroundColor(color);
        place.setText(text);
    }

    private File cache() { return new File(getFilesDir(), "bukovel.json"); }

    private void load(Location l) {
        if (loading || System.currentTimeMillis() - lastTry < 60000) return;
        loading = true;
        lastTry = System.currentTimeMillis();
        String around = "(around:6000," + l.getLatitude() + "," + l.getLongitude() + ");";
        String q = "[out:json][timeout:25];(way[\"piste:type\"=\"downhill\"]" + around
                + "way[\"aerialway\"]" + around + ");out tags geom;";
        new Thread(() -> {
            try {
                HttpURLConnection c = (HttpURLConnection)
                        new URL("https://overpass-api.de/api/interpreter").openConnection();
                c.setConnectTimeout(15000);
                c.setReadTimeout(30000);
                c.setRequestProperty("User-Agent", "SnowSpeed/1.0 (personal app)");
                c.setDoOutput(true);
                try (OutputStream o = c.getOutputStream()) {
                    o.write(("data=" + URLEncoder.encode(q, "UTF-8")).getBytes("UTF-8"));
                }
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                try (InputStream in = c.getInputStream()) {
                    byte[] b = new byte[8192];
                    for (int n; (n = in.read(b)) > 0; ) buf.write(b, 0, n);
                }
                String json = buf.toString("UTF-8");
                List<Way> found = parse(json);
                if (!found.isEmpty()) {
                    ways = found;
                    Files.write(cache().toPath(), json.getBytes(StandardCharsets.UTF_8));
                }
                runOnUiThread(() -> { center = l; status.setText("Карту трас завантажено"); });
            } catch (Exception e) {
                runOnUiThread(() -> status.setText("Не вдалося завантажити траси"));
            } finally {
                loading = false;
            }
        }).start();
    }

    private static List<Way> parse(String json) throws JSONException {
        List<Way> out = new ArrayList<>();
        JSONArray els = new JSONObject(json).getJSONArray("elements");
        List<String> lifts = Arrays.asList("cable_car", "gondola", "mixed_lift", "chair_lift",
                "drag_lift", "t-bar", "j-bar", "platter", "rope_tow", "magic_carpet");
        for (int i = 0; i < els.length(); i++) {
            JSONObject e = els.getJSONObject(i);
            JSONObject t = e.optJSONObject("tags");
            JSONArray g = e.optJSONArray("geometry");
            if (t == null || g == null) continue;
            Way w = new Way();
            w.isLift = lifts.contains(t.optString("aerialway"));
            if (!w.isLift && !"downhill".equals(t.optString("piste:type"))) continue;
            w.area = "yes".equals(t.optString("area"));
            w.name = t.optString("ref",
                    t.optString("piste:name", t.optString("name", "без назви")));
            String level = t.optString("piste:difficulty");
            if (!w.isLift && !level.isEmpty()) {
                String ua = level.equals("novice") || level.equals("easy") ? "легка"
                        : level.equals("intermediate") ? "середня"
                        : level.equals("advanced") || level.equals("expert") ? "складна" : level;
                w.name += " (" + ua + ")";
            }
            w.pts = new double[g.length()][];
            for (int j = 0; j < g.length(); j++) {
                JSONObject p = g.getJSONObject(j);
                w.pts[j] = new double[]{p.getDouble("lat"), p.getDouble("lon")};
            }
            out.add(w);
        }
        return out;
    }

    // відстань у метрах до лінії траси (0, якщо всередині площі)
    private static double distanceTo(Way w, Location l) {
        double ky = 111320, kx = ky * Math.cos(Math.toRadians(l.getLatitude()));
        double best = Double.MAX_VALUE;
        boolean inside = false;
        for (int i = 1; i < w.pts.length; i++) {
            double ax = (w.pts[i - 1][1] - l.getLongitude()) * kx;
            double ay = (w.pts[i - 1][0] - l.getLatitude()) * ky;
            double bx = (w.pts[i][1] - l.getLongitude()) * kx;
            double by = (w.pts[i][0] - l.getLatitude()) * ky;
            double dx = bx - ax, dy = by - ay, len = dx * dx + dy * dy;
            double t = len == 0 ? 0 : Math.max(0, Math.min(1, -(ax * dx + ay * dy) / len));
            best = Math.min(best, Math.hypot(ax + t * dx, ay + t * dy));
            if ((ay > 0) != (by > 0) && ax - ay * dx / dy > 0) inside = !inside;
        }
        return w.area && inside ? 0 : best;
    }

    @Override public void onProviderEnabled(String p) {}
    @Override public void onProviderDisabled(String p) { status.setText("Увімкніть геолокацію"); }
    @Override public void onStatusChanged(String p, int s, Bundle e) {}
}

package com.nightclock.weather;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.location.Address;
import android.location.Geocoder;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Ночные часы: время чч:мм:сс, дата и текущая погода.
 * Белый текст на чёрном фоне, горизонтальная ориентация.
 * Погода — Open-Meteo (бесплатно, без ключа).
 */
public class MainActivity extends Activity {

    // ---------- настройки ----------
    private static final String PREFS = "nightclock";
    private static final String K_MODE = "mode";            // "gps" или "manual"
    private static final String K_LAT = "lat";              // ручной выбор
    private static final String K_LON = "lon";
    private static final String K_NAME = "name";
    private static final String K_LAST_LAT = "last_lat";    // последнее известное место по GPS
    private static final String K_LAST_LON = "last_lon";
    private static final String K_LAST_NAME = "last_name";
    private static final String K_DIM = "dim";

    private static final int REQ_LOCATION = 1001;
    private static final long WEATHER_INTERVAL_MS = 15 * 60 * 1000L;
    private static final long FIX_FRESH_MS = 10 * 60 * 1000L;
    private static final long FIX_TIMEOUT_MS = 25 * 1000L;

    private static final String[] DAYS = {"Воскресенье", "Понедельник", "Вторник", "Среда",
            "Четверг", "Пятница", "Суббота"};
    private static final String[] MONTHS = {"января", "февраля", "марта", "апреля", "мая", "июня",
            "июля", "августа", "сентября", "октября", "ноября", "декабря"};
    private static final String[] COMPASS = {"С", "СВ", "В", "ЮВ", "Ю", "ЮЗ", "З", "СЗ"};

    // Небольшой сдвиг картинки раз в минуту — защита экрана от выгорания.
    private static final int[][] SHIFTS = {{0, 0}, {8, 4}, {-8, 6}, {6, -6}, {-6, -4},
            {10, 0}, {-10, 0}, {0, 8}, {0, -8}};

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private SharedPreferences prefs;

    private View content;
    private TextView tvTime, tvDate, tvLocation, tvUpdated, tvTemp, tvCondition;
    private TextView tvFeels, tvHumidity, tvWind, tvPrecip, btnMenu;

    private boolean dim;
    private boolean permissionAsked;
    private boolean hasWeather;
    private boolean locationHintShown;
    private int lastMinute = -1;
    private int shiftStep;

    private LocationManager activeLm;
    private LocationListener activeListener;
    private Runnable locateTimeout;

    private final Runnable clockTick = new Runnable() {
        @Override
        public void run() {
            updateClock();
            handler.postDelayed(this, 1000 - (System.currentTimeMillis() % 1000) + 5);
        }
    };

    private final Runnable weatherTick = new Runnable() {
        @Override
        public void run() {
            refreshWeather();
        }
    };

    private static class Wx {
        String temp, cond, feels, hum, wind, precip;
    }

    private static class Place {
        String label;
        double lat, lon;
    }

    // ---------- жизненный цикл ----------

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_main);

        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);

        content = findViewById(R.id.content);
        tvTime = findViewById(R.id.tvTime);
        tvDate = findViewById(R.id.tvDate);
        tvLocation = findViewById(R.id.tvLocation);
        tvUpdated = findViewById(R.id.tvUpdated);
        tvTemp = findViewById(R.id.tvTemp);
        tvCondition = findViewById(R.id.tvCondition);
        tvFeels = findViewById(R.id.tvFeels);
        tvHumidity = findViewById(R.id.tvHumidity);
        tvWind = findViewById(R.id.tvWind);
        tvPrecip = findViewById(R.id.tvPrecip);
        btnMenu = findViewById(R.id.btnMenu);

        sizeClock();

        dim = prefs.getBoolean(K_DIM, false);
        applyDim();

        content.setOnClickListener(v -> toggleDim());
        btnMenu.setOnClickListener(v -> showMenu());

        hideSystemUi();
    }

    @Override
    protected void onResume() {
        super.onResume();
        hideSystemUi();
        lastMinute = -1;
        handler.removeCallbacks(clockTick);
        handler.post(clockTick);
        refreshWeather();
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(clockTick);
        handler.removeCallbacks(weatherTick);
        cancelLocating();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        io.shutdownNow();
        super.onDestroy();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemUi();
    }

    // ---------- оформление ----------

    @SuppressWarnings("deprecation")
    private void hideSystemUi() {
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            WindowInsetsController c = getWindow().getInsetsController();
            if (c != null) {
                c.hide(WindowInsets.Type.systemBars());
                c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        }
    }

    /** Размер часов подбирается под экран, чтобы время занимало главное место. */
    private void sizeClock() {
        DisplayMetrics dm = getResources().getDisplayMetrics();
        int w = Math.max(dm.widthPixels, dm.heightPixels);
        int h = Math.min(dm.widthPixels, dm.heightPixels);
        float px = Math.min(w / 4.9f, h * 0.28f);
        tvTime.setTextSize(TypedValue.COMPLEX_UNIT_PX, px);
    }

    private void toggleDim() {
        dim = !dim;
        prefs.edit().putBoolean(K_DIM, dim).apply();
        applyDim();
    }

    /** Ночной режим: приглушённый текст и минимальная яркость экрана. */
    private void applyDim() {
        content.setAlpha(dim ? 0.6f : 1f);
        btnMenu.setAlpha(dim ? 0.25f : 0.6f);
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.screenBrightness = dim ? 0.03f : WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
        getWindow().setAttributes(lp);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    // ---------- часы ----------

    private void updateClock() {
        Calendar c = Calendar.getInstance();
        tvTime.setText(String.format(Locale.US, "%02d:%02d:%02d",
                c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE), c.get(Calendar.SECOND)));

        int minute = c.get(Calendar.MINUTE);
        if (minute != lastMinute) {
            lastMinute = minute;
            tvDate.setText(DAYS[c.get(Calendar.DAY_OF_WEEK) - 1] + ", "
                    + c.get(Calendar.DAY_OF_MONTH) + " " + MONTHS[c.get(Calendar.MONTH)]);
            shiftStep = (shiftStep + 1) % SHIFTS.length;
            content.setTranslationX(dp(SHIFTS[shiftStep][0]));
            content.setTranslationY(dp(SHIFTS[shiftStep][1]));
        }
    }

    // ---------- меню ----------

    private void showMenu() {
        final boolean gps = "gps".equals(prefs.getString(K_MODE, "gps"));
        String[] items = new String[]{
                getString(R.string.menu_gps) + (gps ? "   •" : ""),
                getString(R.string.menu_manual) + (!gps ? "   •" : ""),
                getString(dim ? R.string.menu_dim_off : R.string.menu_dim_on),
                getString(R.string.menu_refresh)
        };
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle(R.string.menu_title)
                .setItems(items, (d, which) -> {
                    switch (which) {
                        case 0:
                            prefs.edit().putString(K_MODE, "gps").apply();
                            permissionAsked = false;
                            refreshWeather();
                            break;
                        case 1:
                            showCityInput();
                            break;
                        case 2:
                            toggleDim();
                            break;
                        default:
                            refreshWeather();
                            break;
                    }
                })
                .show();
    }

    private void showCityInput() {
        final EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setHint(R.string.city_hint);
        input.setImeOptions(EditorInfo.IME_ACTION_SEARCH | EditorInfo.IME_FLAG_NO_EXTRACT_UI);

        FrameLayout box = new FrameLayout(this);
        box.setPadding(dp(24), dp(8), dp(24), 0);
        box.addView(input);

        final AlertDialog dlg = new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle(R.string.menu_manual)
                .setView(box)
                .setPositiveButton(R.string.find, (d, w) -> runSearch(input.getText().toString()))
                .setNegativeButton(R.string.cancel, null)
                .create();

        input.setOnEditorActionListener((v, actionId, event) -> {
            dlg.dismiss();
            runSearch(input.getText().toString());
            return true;
        });

        if (dlg.getWindow() != null) {
            dlg.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
        }
        dlg.show();
    }

    private void runSearch(String query) {
        final String q = query == null ? "" : query.trim();
        if (q.isEmpty()) return;
        Toast.makeText(this, R.string.searching, Toast.LENGTH_SHORT).show();
        io.execute(() -> {
            try {
                final List<Place> res = searchPlaces(q);
                runOnUiThread(() -> onPlacesFound(res));
            } catch (Exception e) {
                runOnUiThread(() ->
                        Toast.makeText(MainActivity.this, R.string.search_failed, Toast.LENGTH_LONG).show());
            }
        });
    }

    private void onPlacesFound(final List<Place> places) {
        if (places.isEmpty()) {
            Toast.makeText(this, R.string.not_found, Toast.LENGTH_LONG).show();
            showCityInput();
        } else if (places.size() == 1) {
            choosePlace(places.get(0));
        } else {
            CharSequence[] labels = new CharSequence[places.size()];
            for (int i = 0; i < labels.length; i++) labels[i] = places.get(i).label;
            new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                    .setTitle(R.string.choose_place)
                    .setItems(labels, (d, which) -> choosePlace(places.get(which)))
                    .setNegativeButton(R.string.cancel, null)
                    .show();
        }
    }

    private void choosePlace(Place p) {
        prefs.edit()
                .putString(K_MODE, "manual")
                .putString(K_LAT, fmt(p.lat))
                .putString(K_LON, fmt(p.lon))
                .putString(K_NAME, p.label)
                .apply();
        refreshWeather();
    }

    // ---------- местоположение ----------

    private void refreshWeather() {
        cancelLocating();
        handler.removeCallbacks(weatherTick);
        handler.postDelayed(weatherTick, WEATHER_INTERVAL_MS);

        if ("manual".equals(prefs.getString(K_MODE, "gps"))) {
            String la = prefs.getString(K_LAT, null);
            String lo = prefs.getString(K_LON, null);
            if (la != null && lo != null) {
                try {
                    loadWeatherAsync(Double.parseDouble(la), Double.parseDouble(lo),
                            prefs.getString(K_NAME, null), false);
                    return;
                } catch (NumberFormatException ignored) {
                    // сохранённые координаты повреждены — вернёмся к GPS
                }
            }
            prefs.edit().putString(K_MODE, "gps").apply();
        }
        startGpsFlow();
    }

    private boolean hasLocationPermission() {
        if (Build.VERSION.SDK_INT < 23) return true;
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private void startGpsFlow() {
        if (!hasLocationPermission()) {
            if (!permissionAsked && Build.VERSION.SDK_INT >= 23) {
                permissionAsked = true;
                requestPermissions(new String[]{
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION}, REQ_LOCATION);
            } else {
                useCachedOrMessage(R.string.no_permission);
            }
            return;
        }
        locateAndLoad();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_LOCATION) {
            if (hasLocationPermission()) {
                refreshWeather();
            } else {
                useCachedOrMessage(R.string.no_permission);
            }
        }
    }

    @SuppressWarnings("deprecation")
    private void locateAndLoad() {
        cancelLocating();
        final LocationManager lm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) {
            useCachedOrMessage(R.string.gps_failed);
            return;
        }

        // 1) пробуем последнее известное положение
        Location best = null;
        try {
            for (String p : lm.getProviders(true)) {
                Location l = lm.getLastKnownLocation(p);
                if (l != null && (best == null || l.getTime() > best.getTime())) best = l;
            }
        } catch (SecurityException ignored) {
            // разрешение отозвано
        }
        if (best != null && System.currentTimeMillis() - best.getTime() < FIX_FRESH_MS) {
            onFix(best);
            return;
        }
        final Location stale = best;

        // 2) просим свежее положение у GPS и у сети
        LocationListener listener = new LocationListener() {
            @Override
            public void onLocationChanged(Location location) {
                cancelLocating();
                onFix(location);
            }

            @Override
            public void onStatusChanged(String provider, int status, Bundle extras) {
            }

            @Override
            public void onProviderEnabled(String provider) {
            }

            @Override
            public void onProviderDisabled(String provider) {
            }
        };

        boolean requested = false;
        try {
            if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                lm.requestSingleUpdate(LocationManager.GPS_PROVIDER, listener, Looper.getMainLooper());
                requested = true;
            }
        } catch (SecurityException | IllegalArgumentException ignored) {
            // нет точного разрешения или провайдера
        }
        try {
            if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                lm.requestSingleUpdate(LocationManager.NETWORK_PROVIDER, listener, Looper.getMainLooper());
                requested = true;
            }
        } catch (SecurityException | IllegalArgumentException ignored) {
            // нет разрешения или провайдера
        }

        if (!requested) {
            if (stale != null) onFix(stale);
            else useCachedOrMessage(R.string.gps_off);
            return;
        }

        activeLm = lm;
        activeListener = listener;
        tvLocation.setText(R.string.locating);
        locateTimeout = () -> {
            cancelLocating();
            if (stale != null) onFix(stale);
            else useCachedOrMessage(R.string.gps_failed);
        };
        handler.postDelayed(locateTimeout, FIX_TIMEOUT_MS);
    }

    private void cancelLocating() {
        if (locateTimeout != null) {
            handler.removeCallbacks(locateTimeout);
            locateTimeout = null;
        }
        if (activeLm != null && activeListener != null) {
            try {
                activeLm.removeUpdates(activeListener);
            } catch (SecurityException ignored) {
            }
        }
        activeLm = null;
        activeListener = null;
    }

    private void onFix(Location l) {
        loadWeatherAsync(l.getLatitude(), l.getLongitude(), null, true);
    }

    /** Нет GPS — показываем погоду для последнего известного места, если оно есть. */
    private void useCachedOrMessage(int msgRes) {
        String la = prefs.getString(K_LAST_LAT, null);
        String lo = prefs.getString(K_LAST_LON, null);
        if (la != null && lo != null) {
            try {
                loadWeatherAsync(Double.parseDouble(la), Double.parseDouble(lo),
                        prefs.getString(K_LAST_NAME, null), false);
                if (!locationHintShown) {
                    locationHintShown = true;
                    Toast.makeText(this, msgRes, Toast.LENGTH_LONG).show();
                }
                return;
            } catch (NumberFormatException ignored) {
            }
        }
        tvLocation.setText(msgRes);
    }

    // ---------- погода ----------

    private void loadWeatherAsync(final double lat, final double lon,
                                  final String knownName, final boolean fromGps) {
        io.execute(() -> {
            String name = knownName;
            if (name == null || name.isEmpty()) {
                name = reverseGeocode(lat, lon);
                if (name == null) {
                    name = String.format(Locale.US, "%.2f°, %.2f°", lat, lon);
                }
            }
            final String shownName = name;
            if (fromGps) {
                prefs.edit()
                        .putString(K_LAST_LAT, fmt(lat))
                        .putString(K_LAST_LON, fmt(lon))
                        .putString(K_LAST_NAME, shownName)
                        .apply();
            }
            runOnUiThread(() -> tvLocation.setText(shownName));

            try {
                final Wx wx = fetchWeather(lat, lon);
                runOnUiThread(() -> showWeather(wx));
            } catch (Exception e) {
                runOnUiThread(this::showOffline);
            }
        });
    }

    private Wx fetchWeather(double lat, double lon) throws Exception {
        String url = "https://api.open-meteo.com/v1/forecast"
                + "?latitude=" + fmt(lat) + "&longitude=" + fmt(lon)
                + "&current=temperature_2m,relative_humidity_2m,apparent_temperature,"
                + "precipitation,weather_code,wind_speed_10m,wind_direction_10m"
                + "&wind_speed_unit=ms&timezone=auto";
        JSONObject c = new JSONObject(httpGet(url)).getJSONObject("current");

        Wx w = new Wx();
        w.temp = tempC(c.optDouble("temperature_2m", Double.NaN));
        w.feels = tempC(c.optDouble("apparent_temperature", Double.NaN));
        w.cond = describe(c.optInt("weather_code", -1));

        double hum = c.optDouble("relative_humidity_2m", Double.NaN);
        w.hum = Double.isNaN(hum) ? "—" : Math.round(hum) + " %";

        double ws = c.optDouble("wind_speed_10m", Double.NaN);
        double wd = c.optDouble("wind_direction_10m", Double.NaN);
        if (Double.isNaN(ws)) {
            w.wind = "—";
        } else {
            String dir = Double.isNaN(wd) ? "" : COMPASS[(int) (Math.round(wd / 45.0) % 8)] + " ";
            w.wind = dir + fmt1(ws) + " м/с";
        }

        double pr = c.optDouble("precipitation", Double.NaN);
        w.precip = Double.isNaN(pr) ? "—" : fmt1(pr) + " мм";
        return w;
    }

    private void showWeather(Wx w) {
        hasWeather = true;
        tvTemp.setText(w.temp);
        tvCondition.setText(w.cond);
        tvFeels.setText(w.feels);
        tvHumidity.setText(w.hum);
        tvWind.setText(w.wind);
        tvPrecip.setText(w.precip);
        Calendar c = Calendar.getInstance();
        String hhmm = String.format(Locale.US, "%02d:%02d",
                c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE));
        tvUpdated.setText(getString(R.string.updated, hhmm));
    }

    private void showOffline() {
        if (hasWeather) {
            tvUpdated.setText(R.string.offline);
        } else {
            tvCondition.setText(R.string.no_data);
        }
    }

    // ---------- поиск города и название места ----------

    private List<Place> searchPlaces(String q) throws Exception {
        String url = "https://geocoding-api.open-meteo.com/v1/search?name="
                + URLEncoder.encode(q, "UTF-8") + "&count=6&language=ru&format=json";
        JSONObject root = new JSONObject(httpGet(url));
        JSONArray arr = root.optJSONArray("results");
        List<Place> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.getJSONObject(i);
            String name = clean(o.optString("name", ""));
            String admin = clean(o.optString("admin1", ""));
            String country = clean(o.optString("country", ""));
            StringBuilder sb = new StringBuilder(name);
            if (!admin.isEmpty() && !admin.equals(name)) sb.append(", ").append(admin);
            if (!country.isEmpty()) sb.append(", ").append(country);
            Place p = new Place();
            p.label = sb.toString();
            p.lat = o.getDouble("latitude");
            p.lon = o.getDouble("longitude");
            out.add(p);
        }
        return out;
    }

    @SuppressWarnings("deprecation")
    private String reverseGeocode(double lat, double lon) {
        try {
            if (Geocoder.isPresent()) {
                Geocoder g = new Geocoder(this, Locale.forLanguageTag("ru"));
                List<Address> list = g.getFromLocation(lat, lon, 1);
                if (list != null && !list.isEmpty()) {
                    Address a = list.get(0);
                    String city = firstNonEmpty(a.getLocality(), a.getSubAdminArea(), a.getSubLocality());
                    String s = join(city, clean(a.getAdminArea()));
                    if (!s.isEmpty()) return s;
                }
            }
        } catch (Exception ignored) {
            // пробуем запасной вариант
        }
        try {
            JSONObject o = new JSONObject(httpGet(
                    "https://api.bigdatacloud.net/data/reverse-geocode-client?latitude="
                            + fmt(lat) + "&longitude=" + fmt(lon) + "&localityLanguage=ru"));
            String city = firstNonEmpty(o.optString("city", ""), o.optString("locality", ""));
            String s = join(city, clean(o.optString("principalSubdivision", "")));
            if (!s.isEmpty()) return s;
        } catch (Exception ignored) {
            // покажем координаты
        }
        return null;
    }

    // ---------- вспомогательное ----------

    private static String httpGet(String urlStr) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(urlStr).openConnection();
        try {
            c.setConnectTimeout(10000);
            c.setReadTimeout(15000);
            c.setRequestProperty("Accept", "application/json");
            c.setRequestProperty("User-Agent", "NightClock/1.0 (Android)");
            int code = c.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) throw new IOException("HTTP " + code);
            BufferedReader r = new BufferedReader(
                    new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
            r.close();
            return sb.toString();
        } finally {
            c.disconnect();
        }
    }

    private static String describe(int code) {
        switch (code) {
            case 0: return "Ясно";
            case 1: return "Преимущественно ясно";
            case 2: return "Переменная облачность";
            case 3: return "Пасмурно";
            case 45: case 48: return "Туман";
            case 51: return "Слабая морось";
            case 53: return "Морось";
            case 55: return "Сильная морось";
            case 56: case 57: return "Ледяная морось";
            case 61: return "Небольшой дождь";
            case 63: return "Дождь";
            case 65: return "Сильный дождь";
            case 66: case 67: return "Ледяной дождь";
            case 71: return "Небольшой снег";
            case 73: return "Снег";
            case 75: return "Сильный снег";
            case 77: return "Снежная крупа";
            case 80: return "Небольшой ливень";
            case 81: return "Ливень";
            case 82: return "Сильный ливень";
            case 85: return "Снегопад";
            case 86: return "Сильный снегопад";
            case 95: return "Гроза";
            case 96: case 99: return "Гроза с градом";
            default: return "—";
        }
    }

    private static String fmt(double v) {
        return String.format(Locale.US, "%.4f", v);
    }

    private static String fmt1(double v) {
        return String.format(Locale.forLanguageTag("ru"), "%.1f", v);
    }

    /** +5°, −12°, 0° */
    private static String fmtTemp(double v) {
        long r = Math.round(v);
        String sign = r > 0 ? "+" : (r < 0 ? "−" : "");
        return sign + Math.abs(r) + "°";
    }

    private static String tempC(double v) {
        return Double.isNaN(v) ? "—" : fmtTemp(v) + "C";
    }

    private static String clean(String s) {
        if (s == null) return "";
        s = s.trim();
        return "null".equals(s) ? "" : s;
    }

    private static String firstNonEmpty(String... values) {
        for (String v : values) {
            String c = clean(v);
            if (!c.isEmpty()) return c;
        }
        return "";
    }

    private static String join(String city, String region) {
        if (city.isEmpty()) return region;
        if (region.isEmpty() || region.equals(city)) return city;
        return city + ", " + region;
    }
}

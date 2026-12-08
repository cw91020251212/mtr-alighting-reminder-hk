package hk.mtr.reminder;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.IBinder;
import android.speech.tts.TextToSpeech;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

public final class MtrTrackingService extends Service implements LocationListener {
    public static final String ACTION_STOP = "hk.mtr.reminder.STOP";
    public static final String EXTRA_JOURNEY = "journey";
    public static final String TRACK_CHANNEL = "mtr_tracking";
    private static final String PREFS = "mtr_background_tracker";
    private static final String ONGOING_JOURNEY = "journey";
    private static final int ONGOING_ID = 801;
    private static final double PROXIMITY_METERS = 850.0;

    private LocationManager locations;
    private AudioManager audioManager;
    private JSONObject stationCoords = new JSONObject();
    private JSONObject stationNames = new JSONObject();
    private JSONObject journey = new JSONObject();
    private String lastNearest = "";
    private TextToSpeech tts;
    private boolean ttsReady;

    @Override
    public void onCreate() {
        super.onCreate();
        locations = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        stationCoords = readJsonAsset("station-coords.json");
        stationNames = readJsonAsset("station-names.json");
        ensureChannels();
        tts = new TextToSpeech(getApplicationContext(), status -> {
            if (status == TextToSpeech.SUCCESS) {
                int result = tts.setLanguage(Locale.forLanguageTag("yue-HK"));
                if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
                    tts.setLanguage(Locale.forLanguageTag("zh-HK"));
                }
                ttsReady = true;
            }
        });
    }

    private JSONObject readJsonAsset(String name) {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(getAssets().open(name), StandardCharsets.UTF_8))) {
            StringBuilder text = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) text.append(line);
            return new JSONObject(text.toString());
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopTracking();
            return START_NOT_STICKY;
        }
        String encoded = intent == null ? null : intent.getStringExtra(EXTRA_JOURNEY);
        if (encoded != null && !encoded.trim().isEmpty()) {
            try {
                JSONObject incoming = new JSONObject(encoded);
                SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
                JSONObject previous = new JSONObject(prefs.getString(ONGOING_JOURNEY, "{}"));
                mergeTriggered(incoming, previous);
                journey = incoming;
                prefs.edit().putString(ONGOING_JOURNEY, journey.toString()).apply();
            } catch (JSONException ignored) {
            }
        } else if (journey.length() == 0) {
            try {
                journey = new JSONObject(getSharedPreferences(PREFS, MODE_PRIVATE).getString(ONGOING_JOURNEY, "{}"));
            } catch (JSONException ignored) {
                journey = new JSONObject();
            }
        }
        if (!journey.optBoolean("active")) {
            stopTracking();
            return START_NOT_STICKY;
        }
        startForeground(ONGOING_ID, ongoingNotification());
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED
                && checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            stopTracking();
            return START_NOT_STICKY;
        }
        try {
            locations.requestLocationUpdates(LocationManager.GPS_PROVIDER, 5000L, 0f, this);
        } catch (Exception ignored) {
        }
        try {
            locations.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 10000L, 0f, this);
        } catch (Exception ignored) {
        }
        return START_STICKY;
    }

    private void mergeTriggered(JSONObject incoming, JSONObject previous) {
        String incomingSession = incoming.optString("alarmSession", "");
        if (incomingSession.isEmpty() || !incomingSession.equals(previous.optString("alarmSession", ""))) return;
        JSONArray next = incoming.optJSONArray("triggered");
        if (next == null) next = new JSONArray();
        Set<String> values = new HashSet<>();
        for (int i = 0; i < next.length(); i++) values.add(next.optString(i));
        JSONArray prior = previous.optJSONArray("triggered");
        if (prior == null) return;
        for (int i = 0; i < prior.length(); i++) {
            String value = prior.optString(i);
            if (values.add(value)) next.put(value);
        }
        try {
            incoming.put("triggered", next);
        } catch (JSONException ignored) {
        }
    }

    @Override
    public void onLocationChanged(Location location) {
        if (!journey.optBoolean("active")) return;
        StationPoint point = nearest(location.getLatitude(), location.getLongitude());
        if (point == null || point.distance > PROXIMITY_METERS) {
            lastNearest = "";
            return;
        }
        if (point.code.equals(lastNearest)) return;
        lastNearest = point.code;
        JSONArray path = journey.optJSONArray("path");
        if (path == null) return;
        int stationIndex = indexOf(path, point.code);
        int destinationIndex = lastIndexOf(path, journey.optString("destination"));
        String destination = journey.optString("destination");
        boolean hasProgress = journey.optBoolean("hasJourneyProgress");
        boolean terminal = point.code.equals(destination);
        boolean terminalPre = stationIndex >= 0 && destinationIndex == stationIndex + 1;
        if (!terminal && !terminalPre && stationIndex == 0 && !hasProgress) {
            hasProgress = true;
            try {
                journey.put("hasJourneyProgress", true);
                saveJourney();
            } catch (JSONException ignored) {
            }
        }
        JSONArray alerts = journey.optJSONArray("alerts");
        if (alerts == null) return;
        JSONArray triggered = journey.optJSONArray("triggered");
        if (triggered == null) triggered = new JSONArray();
        for (int i = 0; i < alerts.length(); i++) {
            JSONObject alert = alerts.optJSONObject(i);
            if (alert == null || !point.code.equals(alert.optString("station"))) continue;
            String mode = alert.optString("mode", "full");
            String id = alert.optString("id");
            if ("off".equals(mode) || contains(triggered, id)) continue;
            boolean isPre = "destination-pre".equals(alert.optString("kind"));
            boolean validPre = !isPre || (stationIndex >= 0 && destinationIndex == stationIndex + 1);
            boolean canTrigger = hasProgress || !(terminal || terminalPre);
            if (!validPre || !canTrigger) continue;
            triggered.put(id);
            try {
                journey.put("triggered", triggered);
                saveJourney();
            } catch (JSONException ignored) {
            }
            if (!MainActivity.isVisible) showArrival(alert, point.code);
        }
    }

    private void showArrival(JSONObject alert, String station) {
        String kind = alert.optString("kind");
        String name = stationNames.optString(alert.optString("station"), station);
        String destination = stationNames.optString(journey.optString("destination"), journey.optString("destination"));
        String title;
        String body;
        String speech;
        switch (kind) {
            case "destination-pre":
                title = "準備落車";
                body = "下一站係終點【" + destination + "】。";
                speech = "而家到咗" + name + "站，下一站係終點" + destination + "站。";
                break;
            case "destination":
                title = "終點落車提示";
                body = "已到達終點【" + destination + "】，請落車。";
                speech = "而家到咗" + destination + "終點站，請落車。";
                break;
            case "transfer":
                title = "準備轉車";
                body = "已到達【" + name + "】，請按你計劃轉乘。";
                speech = "已到達" + name + "站，請準備轉車。";
                break;
            default:
                title = "到達提示站";
                body = "已到達【" + name + "】。";
                speech = "已到達" + name + "站。";
                break;
        }
        int notificationId = Math.max(1, alert.optString("id").hashCode() & Integer.MAX_VALUE);
        Intent notification = new Intent(this, AlertReceiver.class)
                .putExtra("title", title)
                .putExtra("body", body)
                .putExtra("voice", speech)
                .putExtra("notificationId", notificationId);
        sendBroadcast(notification);
        if (hasBluetoothHeadsetConnected()) speak(speech);
    }

    private void speak(String text) {
        if (ttsReady && tts != null && text != null && hasBluetoothHeadsetConnected()) {
            tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "mtr-service-" + System.currentTimeMillis());
        }
    }

    private boolean hasBluetoothHeadsetConnected() {
        if (audioManager == null) return false;
        for (AudioDeviceInfo device : audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            int type = device.getType();
            if (type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                    || (Build.VERSION.SDK_INT >= 31 && type == AudioDeviceInfo.TYPE_BLE_HEADSET)) return true;
        }
        return false;
    }

    private StationPoint nearest(double latitude, double longitude) {
        StationPoint best = null;
        java.util.Iterator<String> keys = stationCoords.keys();
        while (keys.hasNext()) {
            String code = keys.next();
            JSONArray coord = stationCoords.optJSONArray(code);
            if (coord == null || coord.length() < 2) continue;
            double distance = distanceMeters(latitude, longitude, coord.optDouble(0), coord.optDouble(1));
            if (best == null || distance < best.distance) best = new StationPoint(code, distance);
        }
        return best;
    }

    private static double distanceMeters(double lat1, double lon1, double lat2, double lon2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double h = Math.pow(Math.sin(dLat / 2), 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) * Math.pow(Math.sin(dLon / 2), 2);
        return 12742000.0 * Math.atan2(Math.sqrt(h), Math.sqrt(Math.max(0, 1 - h)));
    }

    private int indexOf(JSONArray array, String value) {
        for (int i = 0; i < array.length(); i++) if (value.equals(array.optString(i))) return i;
        return -1;
    }

    private int lastIndexOf(JSONArray array, String value) {
        int result = -1;
        for (int i = 0; i < array.length(); i++) if (value.equals(array.optString(i))) result = i;
        return result;
    }

    private boolean contains(JSONArray array, String value) {
        for (int i = 0; i < array.length(); i++) if (value.equals(array.optString(i))) return true;
        return false;
    }

    private void saveJourney() {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(ONGOING_JOURNEY, journey.toString()).apply();
    }

    private Notification ongoingNotification() {
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent content = PendingIntent.getActivity(this, 800, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, TRACK_CHANNEL) : new Notification.Builder(this);
        return builder.setSmallIcon(android.R.drawable.ic_menu_mylocation)
                .setContentTitle("港鐵行程追蹤中")
                .setContentText("背景定位已開啟，到達提示站時會提醒你。")
                .setCategory(Notification.CATEGORY_SERVICE)
                .setOngoing(true)
                .setContentIntent(content)
                .build();
    }

    private void ensureChannels() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager manager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        manager.createNotificationChannel(new NotificationChannel(TRACK_CHANNEL, "背景行程追蹤", NotificationManager.IMPORTANCE_LOW));
        NotificationChannel alert = new NotificationChannel(MainActivity.ALERT_CHANNEL, "港鐵到站提示", NotificationManager.IMPORTANCE_HIGH);
        alert.enableVibration(true);
        alert.setSound(android.media.RingtoneManager.getDefaultUri(android.media.RingtoneManager.TYPE_NOTIFICATION),
                new android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION).build());
        manager.createNotificationChannel(alert);
    }

    private void stopTracking() {
        try {
            if (locations != null) locations.removeUpdates(this);
        } catch (Exception ignored) {
        }
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE);
        else stopForeground(true);
        stopSelf();
    }

    @Override
    public void onDestroy() {
        try {
            if (locations != null) locations.removeUpdates(this);
        } catch (Exception ignored) {
        }
        if (tts != null) {
            tts.stop();
            tts.shutdown();
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private static final class StationPoint {
        final String code;
        final double distance;
        StationPoint(String code, double distance) { this.code = code; this.distance = distance; }
    }
}

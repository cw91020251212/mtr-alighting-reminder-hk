package hk.mtr.reminder;

import android.Manifest;
import android.app.Activity;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.RingtoneManager;
import android.media.ToneGenerator;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.view.View;
import android.webkit.GeolocationPermissions;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public final class MainActivity extends Activity implements LocationListener {
    static final String WEB_HOST = "cw91020251212.github.io";
    static final String WEB_ORIGIN = "https://cw91020251212.github.io";
    static final String ALERT_CHANNEL = "mtr_arrival_sound_v2";
    static volatile boolean isVisible;
    private static final int REQUEST_PERMISSIONS = 40;
    private static final String SETTINGS = "mtr_background_tracker";
    private static final String JOURNEY_KEY = "journey";
    private static final String BRIDGE_SCRIPT = "(function(){try{var key='mtr-smart-alert-web-v4';if(window.saveJourney&&!window.saveJourney.__mtrAndroidWrapped){var original=window.saveJourney;window.saveJourney=function(){var result=original.apply(this,arguments);try{var state=localStorage.getItem(key);if(state)AndroidMtrAlarm.syncJourney(state)}catch(e){}return result};window.saveJourney.__mtrAndroidWrapped=true;}if(window.journey&&window.journey.active)AndroidMtrAlarm.startUiLocation();var s=localStorage.getItem(key);if(s)AndroidMtrAlarm.syncJourney(s);}catch(e){}})();";

    private WebView web;
    private LocationManager locations;
    private AudioManager audioManager;
    private TextToSpeech tts;
    private boolean ttsReady;
    private boolean pageReady;
    private String pendingJourney;
    private String pendingProfileId;
    private String pendingProfileOrigin;
    private String pendingProfileDestination;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        rememberScheduledProfile(getIntent());
        getWindow().setStatusBarColor(0xff123c68);
        getWindow().setNavigationBarColor(0xff182128);
        locations = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        createChannels();
        tts = new TextToSpeech(this, status -> {
            if (status == TextToSpeech.SUCCESS) {
                int result = tts.setLanguage(Locale.forLanguageTag("yue-HK"));
                if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
                    tts.setLanguage(Locale.forLanguageTag("zh-HK"));
                }
                ttsReady = true;
            }
        });

        WebView view = new WebView(this);
        web = view;
        WebSettings settings = view.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setGeolocationEnabled(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setUserAgentString(settings.getUserAgentString() + " MTRReminderAndroid/1.1");
        view.addJavascriptInterface(new AndroidMtrAlarm(), "AndroidMtrAlarm");
        view.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback callback) {
                boolean allowed = WEB_ORIGIN.equals(origin)
                        && checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
                callback.invoke(origin, allowed, false);
            }
        });
        view.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                return !WEB_HOST.equals(uri.getHost());
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                Uri uri = Uri.parse(url);
                if (WEB_HOST.equals(uri.getHost())) {
                    pageReady = true;
                    view.evaluateJavascript(BRIDGE_SCRIPT, value -> applyPendingCommuteProfile());
                }
            }
        });
        view.setOverScrollMode(View.OVER_SCROLL_NEVER);
        setContentView(view);
        view.loadUrl("https://cw91020251212.github.io/mtr-alighting-reminder-hk/?android=1");
        requestRuntimePermissions();
        DailyScheduleReceiver.restore(this);
    }

    private void rememberScheduledProfile(Intent intent) {
        if (intent == null || !intent.hasExtra("profileId")) return;
        pendingProfileId = intent.getStringExtra("profileId");
        pendingProfileOrigin = intent.getStringExtra("origin");
        pendingProfileDestination = intent.getStringExtra("destination");
    }

    private void applyPendingCommuteProfile() {
        if (!pageReady || web == null || pendingProfileId == null
                || pendingProfileOrigin == null || pendingProfileDestination == null) return;
        String script = "if(typeof applyScheduledCommuteProfile==='function')applyScheduledCommuteProfile("
                + JSONObject.quote(pendingProfileId) + "," + JSONObject.quote(pendingProfileOrigin) + ","
                + JSONObject.quote(pendingProfileDestination) + ")";
        pendingProfileId = null;
        pendingProfileOrigin = null;
        pendingProfileDestination = null;
        web.evaluateJavascript(script, null);
    }

    private void createChannels() {
        NotificationManager manager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel tracking = new NotificationChannel(MtrTrackingService.TRACK_CHANNEL, "背景行程追蹤", NotificationManager.IMPORTANCE_LOW);
            manager.createNotificationChannel(tracking);
            Uri sound = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);
            android.media.AudioAttributes attributes = new android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION).build();
            NotificationChannel alert = new NotificationChannel(ALERT_CHANNEL, "港鐵到站提示", NotificationManager.IMPORTANCE_HIGH);
            alert.enableVibration(true);
            alert.setSound(sound, attributes);
            manager.createNotificationChannel(alert);
            NotificationChannel schedule = new NotificationChannel(DailyScheduleReceiver.CHANNEL, "每日通勤提醒", NotificationManager.IMPORTANCE_DEFAULT);
            schedule.enableVibration(true);
            schedule.setSound(sound, attributes);
            manager.createNotificationChannel(schedule);
        }
    }

    private void requestRuntimePermissions() {
        List<String> missing = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            missing.add(Manifest.permission.ACCESS_FINE_LOCATION);
        }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            missing.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!missing.isEmpty()) requestPermissions(missing.toArray(new String[0]), REQUEST_PERMISSIONS);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode != REQUEST_PERMISSIONS) return;
        if (pendingJourney != null && checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
            String pending = pendingJourney;
            pendingJourney = null;
            syncJourney(pending);
        }
    }

    private void syncJourney(String json) {
        final JSONObject state;
        try {
            state = new JSONObject(json);
        } catch (Exception e) {
            return;
        }
        Intent intent = new Intent(this, MtrTrackingService.class);
        if (!state.optBoolean("active")) {
            stopUiLocation();
            intent.setAction(MtrTrackingService.ACTION_STOP);
            startService(intent);
            return;
        }
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED
                && checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            pendingJourney = json;
            requestRuntimePermissions();
            return;
        }
        intent.putExtra(MtrTrackingService.EXTRA_JOURNEY, json);
        try {
            startForegroundService(intent);
        } catch (IllegalStateException e) {
            Toast.makeText(this, "請返回港鐵提醒畫面，再開始背景追蹤。", Toast.LENGTH_LONG).show();
        }
    }

    private void startUiLocation() {
        stopUiLocation();
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED
                && checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            showPageMessage("尚未授予定位權限，請允許精確位置。", true);
            return;
        }
        boolean requested = false;
        for (String provider : new String[]{LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER}) {
            try {
                if (!locations.isProviderEnabled(provider)) continue;
                Location last = locations.getLastKnownLocation(provider);
                if (last != null) onLocationChanged(last);
                locations.requestLocationUpdates(provider, 2500L, 0f, this, Looper.getMainLooper());
                requested = true;
            } catch (SecurityException | IllegalArgumentException ignored) {
            }
        }
        if (requested) showPageMessage("Android 原生定位已啟動，正在取得位置…", false);
        else showPageMessage("手機定位服務未開啟，請開啟 GPS／定位服務。", true);
    }

    private void stopUiLocation() {
        try {
            if (locations != null) locations.removeUpdates(this);
        } catch (Exception ignored) {
        }
    }

    private void showPageMessage(String message, boolean error) {
        if (web == null || !pageReady) return;
        String safe = JSONObject.quote(message);
        web.evaluateJavascript("if(typeof journey!=='undefined'){journey.message=" + safe + ";renderAll()}", null);
    }

    @Override
    public void onLocationChanged(Location location) {
        if (web != null && pageReady) {
            web.evaluateJavascript("if(typeof processLocation==='function')processLocation(" + location.getLatitude() + "," + location.getLongitude() + "," + location.getAccuracy() + ")", null);
        }
    }

    @Override
    public void onProviderDisabled(String provider) {
        showPageMessage("手機定位服務已關閉，請開啟 GPS／定位服務。", true);
    }

    @Override
    public void onProviderEnabled(String provider) {
    }

    @Override
    protected void onResume() {
        super.onResume();
        isVisible = true;
        if (pageReady && web != null) web.evaluateJavascript("if(typeof journey!=='undefined'&&journey?.active)AndroidMtrAlarm.startUiLocation()", null);
    }

    @Override
    protected void onPause() {
        isVisible = false;
        stopUiLocation();
        super.onPause();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        rememberScheduledProfile(intent);
        applyPendingCommuteProfile();
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) web.goBack(); else super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        isVisible = false;
        stopUiLocation();
        if (tts != null) {
            tts.stop();
            tts.shutdown();
        }
        super.onDestroy();
    }

    boolean hasBluetoothHeadsetConnected() {
        if (audioManager == null) return false;
        for (AudioDeviceInfo device : audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            int type = device.getType();
            if (type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                    || (Build.VERSION.SDK_INT >= 31 && type == AudioDeviceInfo.TYPE_BLE_HEADSET)) return true;
        }
        return false;
    }

    private void playAlarmTone() {
        try {
            ToneGenerator tone = new ToneGenerator(AudioManager.STREAM_MUSIC, 90);
            tone.startTone(ToneGenerator.TONE_PROP_BEEP2, 850);
            new Handler(Looper.getMainLooper()).postDelayed(tone::release, 1100L);
            if (Build.VERSION.SDK_INT >= 31) {
                android.os.VibratorManager manager = (android.os.VibratorManager) getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
                if (manager != null) manager.getDefaultVibrator().vibrate(android.os.VibrationEffect.createWaveform(new long[]{0, 250, 100, 250, 100, 500}, -1));
            } else {
                android.os.Vibrator vibrator = (android.os.Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
                if (vibrator != null && vibrator.hasVibrator()) vibrator.vibrate(new long[]{0, 250, 100, 250, 100, 500}, -1);
            }
        } catch (Exception ignored) {
        }
    }

    private void speakOnHeadset(String text) {
        if (!hasBluetoothHeadsetConnected() || !ttsReady || tts == null || text == null || text.trim().isEmpty()) return;
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "mtr-voice-" + System.currentTimeMillis());
    }

    public final class AndroidMtrAlarm {
        @JavascriptInterface
        public void syncJourney(String json) {
            runOnUiThread(() -> MainActivity.this.syncJourney(json));
        }

        @JavascriptInterface
        public void startUiLocation() {
            runOnUiThread(MainActivity.this::startUiLocation);
        }

        @JavascriptInterface
        public void stopUiLocation() {
            runOnUiThread(MainActivity.this::stopUiLocation);
        }

        @JavascriptInterface
        public void playAlarm() {
            runOnUiThread(MainActivity.this::playAlarmTone);
        }

        @JavascriptInterface
        public void speak(String text) {
            runOnUiThread(() -> MainActivity.this.speakOnHeadset(text));
        }

        @JavascriptInterface
        public void testVoice(String text) {
            runOnUiThread(() -> {
                playAlarmTone();
                if (hasBluetoothHeadsetConnected()) new Handler(Looper.getMainLooper()).postDelayed(() -> speakOnHeadset(text), 250L);
                else Toast.makeText(MainActivity.this, "未連接藍牙耳機：只播放提示聲。", Toast.LENGTH_SHORT).show();
            });
        }

        @JavascriptInterface
        public boolean hasBluetoothHeadsetConnected() {
            return MainActivity.this.hasBluetoothHeadsetConnected();
        }

        @JavascriptInterface
        public void configureDailySchedule(boolean enabled, String start, String end, String daysJson, String profilesJson) {
            runOnUiThread(() -> {
                DailyScheduleReceiver.configure(MainActivity.this, enabled, start, end, daysJson, profilesJson);
                if (enabled && Build.VERSION.SDK_INT >= 33
                        && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQUEST_PERMISSIONS);
                }
            });
        }
    }
}

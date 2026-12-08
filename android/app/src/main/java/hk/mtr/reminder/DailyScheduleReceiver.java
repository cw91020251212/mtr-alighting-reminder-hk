package hk.mtr.reminder;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.media.RingtoneManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.Calendar;

public final class DailyScheduleReceiver extends BroadcastReceiver {
    public static final String CHANNEL = "mtr_daily_schedule";
    public static final String ACTION_START = "hk.mtr.reminder.DAILY_START";
    public static final String ACTION_END = "hk.mtr.reminder.DAILY_END";
    static final String PREFS = "mtr_background_tracker";
    static final String ENABLED = "daily_enabled";
    static final String START = "daily_start";
    static final String END = "daily_end";
    private static final String DAYS = "daily_days";
    private static final String PROFILES = "commute_profiles";
    private static final DateTimeFormatter FORMAT = DateTimeFormatter.ofPattern("HH:mm");

    public static void configure(Context context, boolean enabled, String start, String end,
                                 String daysJson, String profilesJson) {
        if (!isValid(start)) start = "07:30";
        if (!isValid(end)) end = "18:00";
        String safeDays = normalizeDays(daysJson);
        String safeProfiles = normalizeProfiles(profilesJson);
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        prefs.edit().putBoolean(ENABLED, enabled).putString(START, start).putString(END, end)
                .putString(DAYS, safeDays).putString(PROFILES, safeProfiles).apply();
        cancel(context, ACTION_START, 820);
        cancel(context, ACTION_END, 821);
        if (!enabled) return;
        scheduleNext(context, ACTION_START, 820, start, safeDays);
        scheduleNext(context, ACTION_END, 821, end, safeDays);
    }

    public static void restore(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (!prefs.getBoolean(ENABLED, false)) return;
        String days = normalizeDays(prefs.getString(DAYS, "[1,2,3,4,5]"));
        scheduleNext(context, ACTION_START, 820, prefs.getString(START, "07:30"), days);
        scheduleNext(context, ACTION_END, 821, prefs.getString(END, "18:00"), days);
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent == null ? "" : intent.getAction();
        if (!ACTION_START.equals(action) && !ACTION_END.equals(action)) return;
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (!prefs.getBoolean(ENABLED, false)) return;
        boolean isStart = ACTION_START.equals(action);
        String time = prefs.getString(isStart ? START : END, isStart ? "07:30" : "18:00");
        String profileId = isStart ? "work" : "home";
        int notificationId = isStart ? 820 : 821;
        JSONObject profile = getProfile(prefs.getString(PROFILES, "[]"), profileId);
        showNotification(context, notificationId, profileId, profile);
        scheduleNext(context, action, notificationId, time,
                normalizeDays(prefs.getString(DAYS, "[1,2,3,4,5]")));
    }

    private static void showNotification(Context context, int id, String profileId, JSONObject profile) {
        if (Build.VERSION.SDK_INT >= 33
                && context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return;
        NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) return;
        if (Build.VERSION.SDK_INT >= 26 && manager.getNotificationChannel(CHANNEL) == null) {
            NotificationChannel channel = new NotificationChannel(CHANNEL, "每日通勤提醒", NotificationManager.IMPORTANCE_DEFAULT);
            channel.enableVibration(true);
            channel.setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION),
                    new android.media.AudioAttributes.Builder()
                            .setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION)
                            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION).build());
            manager.createNotificationChannel(channel);
        }
        String name = profile.optString("name", "通勤");
        String route = profile.optString("route", "");
        String origin = profile.optString("origin", profileId.equals("work") ? "TWO" : "TSW");
        String destination = profile.optString("destination", profileId.equals("work") ? "TSW" : "TWO");
        Intent openApp = new Intent(context, MainActivity.class)
                .setAction("hk.mtr.reminder.OPEN_COMMUTE_PROFILE")
                .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra("profileId", profileId)
                .putExtra("origin", origin)
                .putExtra("destination", destination);
        PendingIntent content = PendingIntent.getActivity(context, id, openApp,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(context, CHANNEL) : new Notification.Builder(context);
        String body = (route.isEmpty() ? "" : route + "。")
                + "按一下通知載入路線，進入後再按「開始靜默追蹤」。";
        manager.notify(id, builder.setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(name + "路線提醒").setContentText(body)
                .setStyle(new Notification.BigTextStyle().bigText(body))
                .setCategory(Notification.CATEGORY_REMINDER).setAutoCancel(true)
                .setContentIntent(content).build());
    }

    private static void scheduleNext(Context context, String action, int requestCode, String time, String daysJson) {
        if (!isValid(time)) return;
        LocalTime target = LocalTime.parse(time, FORMAT);
        Calendar now = Calendar.getInstance();
        Calendar next = (Calendar) now.clone();
        next.set(Calendar.HOUR_OF_DAY, target.getHour());
        next.set(Calendar.MINUTE, target.getMinute());
        next.set(Calendar.SECOND, 0);
        next.set(Calendar.MILLISECOND, 0);
        if (!next.after(now)) next.add(Calendar.DAY_OF_YEAR, 1);
        boolean[] activeDays = parseDays(daysJson);
        for (int offset = 0; offset < 7; offset++) {
            int day = next.get(Calendar.DAY_OF_WEEK) == Calendar.SUNDAY
                    ? 0 : next.get(Calendar.DAY_OF_WEEK) - Calendar.MONDAY + 1;
            if (day >= 0 && day < activeDays.length && activeDays[day]) break;
            next.add(Calendar.DAY_OF_YEAR, 1);
        }
        PendingIntent operation = pendingIntent(context, action, requestCode);
        AlarmManager manager = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (manager != null) manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next.getTimeInMillis(), operation);
    }

    private static void cancel(Context context, String action, int requestCode) {
        AlarmManager manager = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (manager != null) manager.cancel(pendingIntent(context, action, requestCode));
    }

    private static PendingIntent pendingIntent(Context context, String action, int requestCode) {
        Intent intent = new Intent(context, DailyScheduleReceiver.class).setAction(action);
        return PendingIntent.getBroadcast(context, requestCode, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private static String normalizeDays(String json) {
        boolean[] selected = parseDays(json);
        JSONArray result = new JSONArray();
        for (int day = 0; day < selected.length; day++) if (selected[day]) result.put(day);
        if (result.length() == 0) {
            for (int day = 0; day < 7; day++) result.put(day);
        }
        return result.toString();
    }

    private static boolean[] parseDays(String json) {
        boolean[] selected = new boolean[7];
        try {
            JSONArray values = new JSONArray(json == null ? "[]" : json);
            for (int index = 0; index < values.length(); index++) {
                int day = values.optInt(index, -1);
                if (day >= 0 && day < selected.length) selected[day] = true;
            }
        } catch (Exception ignored) {
        }
        boolean any = false;
        for (boolean value : selected) any |= value;
        if (!any) for (int day = 0; day < selected.length; day++) selected[day] = true;
        return selected;
    }

    private static String normalizeProfiles(String json) {
        try {
            JSONArray profiles = new JSONArray(json == null ? "[]" : json);
            for (int i = 0; i < profiles.length(); i++) {
                JSONObject profile = profiles.optJSONObject(i);
                if (profile != null && ("work".equals(profile.optString("id"))
                        || "home".equals(profile.optString("id")))) return profiles.toString();
            }
        } catch (Exception ignored) {
        }
        return "[{\"id\":\"work\",\"name\":\"返工\",\"origin\":\"TWO\",\"destination\":\"TSW\",\"route\":\"太和 → 荃灣\"},"
                + "{\"id\":\"home\",\"name\":\"放工\",\"origin\":\"TSW\",\"destination\":\"TWO\",\"route\":\"荃灣 → 太和\"}]";
    }

    private static JSONObject getProfile(String json, String profileId) {
        try {
            JSONArray profiles = new JSONArray(json);
            for (int i = 0; i < profiles.length(); i++) {
                JSONObject profile = profiles.optJSONObject(i);
                if (profile != null && profileId.equals(profile.optString("id"))) return profile;
            }
        } catch (Exception ignored) {
        }
        JSONObject fallback = new JSONObject();
        try {
            fallback.put("id", profileId).put("name", profileId.equals("work") ? "返工" : "放工")
                    .put("origin", profileId.equals("work") ? "TWO" : "TSW")
                    .put("destination", profileId.equals("work") ? "TSW" : "TWO");
        } catch (Exception ignored) {
        }
        return fallback;
    }

    private static boolean isValid(String value) {
        if (value == null) return false;
        try {
            LocalTime.parse(value, FORMAT);
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }
}

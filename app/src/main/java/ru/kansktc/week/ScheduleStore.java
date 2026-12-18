package ru.kansktc.week;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.text.ParsePosition;
import java.text.SimpleDateFormat;
import java.util.*;

final class ScheduleStore {
    static final String BASE = "https://pro.kansk-tc.ru";
    static final TimeZone ZONE = TimeZone.getTimeZone("Asia/Krasnoyarsk");
    static final Object SYNC_LOCK = new Object();

    static SharedPreferences settings(Context context) {
        return context.getSharedPreferences("MainActivity", Context.MODE_PRIVATE);
    }

    private static String groupKey(boolean curator) {
        return curator ? "curatorGroupId" : "studentGroupId";
    }

    private static String groupNameKey(boolean curator) {
        return curator ? "curatorGroupName" : "studentGroupName";
    }

    static synchronized void migrateGroupSelection(Context context) {
        SharedPreferences preferences = settings(context);
        if (!preferences.contains("groupId")) return;
        boolean curator = "teacher".equals(preferences.getString("workspaceRole", ""));
        SharedPreferences.Editor editor = preferences.edit();
        if (!preferences.contains(groupKey(curator))) {
            editor.putString(groupKey(curator), preferences.getString("groupId", ""))
                .putString(groupNameKey(curator), preferences.getString("groupName", ""));
        }
        editor.remove("groupId").remove("groupName").apply();
    }

    static String groupId(Context context, boolean curator) {
        migrateGroupSelection(context);
        return settings(context).getString(groupKey(curator), "");
    }

    static String groupName(Context context, boolean curator) {
        return settings(context).getString(groupNameKey(curator), "");
    }

    static void selectGroup(Context context, boolean curator, String id, String name) {
        settings(context).edit().putString(groupKey(curator), id)
            .putString(groupNameKey(curator), name).apply();
    }

    static String activeGroup(Context context) {
        return groupId(context, "teacher".equals(settings(context).getString("workspaceRole", "")));
    }

    static String room(JSONObject lesson) {
        return lesson.isNull("classroom") ? "" : lesson.optString("classroom").trim();
    }

    static String date(Date date) {
        SimpleDateFormat format = new SimpleDateFormat("yyyy.MM.dd", Locale.ROOT);
        format.setTimeZone(ZONE);
        return format.format(date);
    }

    static String dayHeading(String key) {
        SimpleDateFormat parser = new SimpleDateFormat("yyyy.MM.dd", Locale.ROOT);
        parser.setTimeZone(ZONE);
        parser.setLenient(false);
        ParsePosition position = new ParsePosition(0);
        Date date = parser.parse(key, position);
        if (date == null || position.getIndex() != key.length()) return "";

        Locale russian = new Locale("ru", "RU");
        SimpleDateFormat display = new SimpleDateFormat("EEEE d MMMM", russian);
        display.setTimeZone(ZONE);
        String heading = display.format(date);
        return heading.substring(0, 1).toUpperCase(russian) + heading.substring(1);
    }

    static String weekKey(String group, Date date) {
        Calendar monday = Calendar.getInstance(ZONE);
        monday.setTime(date);
        monday.add(Calendar.DAY_OF_YEAR, -((monday.get(Calendar.DAY_OF_WEEK) + 5) % 7));
        return group + ":" + date(monday.getTime());
    }

    static JSONArray cached(Context context, String key) {
        try {
            String raw = context.getSharedPreferences("schedule", Context.MODE_PRIVATE).getString(key, null);
            return raw == null ? null : new JSONArray(raw);
        } catch (Exception ignored) {
            return null;
        }
    }

    static boolean isFresh(Context context, String key, int minutes) {
        long time = context.getSharedPreferences("schedule", Context.MODE_PRIVATE).getLong(key + ":time", 0);
        long elapsed = System.currentTimeMillis() - time;
        return elapsed >= 0 && elapsed < minutes * 60_000L;
    }

    static JSONArray sync(Context context, String group, Date date, boolean force) throws Exception {
        String key = weekKey(group, date);
        synchronized (SYNC_LOCK) {
            SharedPreferences cache = context.getSharedPreferences("schedule", Context.MODE_PRIVATE);
            JSONArray previous = cached(context, key);
            long elapsed = System.currentTimeMillis() - cache.getLong(key + ":time", 0);
            long interval = settings(context).getInt("syncMinutes", 5) * 60_000L;
            if (!force && previous != null && elapsed >= 0 && elapsed < interval) return previous;
            JSONArray latest = request("getGroupTimetable", "group_id=" + group
                + "&date=" + date(date) + "&mode=week");
            for (int i = 0; i < latest.length(); i++) {
                JSONObject day = latest.optJSONObject(i);
                if (day == null || day.optJSONArray("lessons") == null) throw new IOException("Invalid timetable");
            }
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
            cache.edit().putString(key, latest.toString()).putLong(key + ":time", System.currentTimeMillis()).apply();
            if (group.equals(activeGroup(context))
                    && key.equals(weekKey(group, new Date()))) {
                LessonAlerts.sync(context, group, previous, latest);
            }
            return latest;
        }
    }

    static JSONArray request(String method, String form) throws Exception {
        URL url = new URL(BASE + "/procollege/core_procollege/helpers/rest/" + method);
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        try {
            connection.setConnectTimeout(10000);
            connection.setReadTimeout(10000);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            try (OutputStream body = connection.getOutputStream()) {
                body.write(form.getBytes(StandardCharsets.UTF_8));
            }
            if (connection.getResponseCode() != 200) throw new IOException("HTTP " + connection.getResponseCode());
            try (Reader reader = new InputStreamReader(connection.getInputStream(), StandardCharsets.UTF_8)) {
                StringBuilder json = new StringBuilder();
                char[] buffer = new char[4096];
                int count;
                while ((count = reader.read(buffer)) != -1) json.append(buffer, 0, count);
                return new JSONArray(json.toString());
            }
        } finally {
            connection.disconnect();
        }
    }
}

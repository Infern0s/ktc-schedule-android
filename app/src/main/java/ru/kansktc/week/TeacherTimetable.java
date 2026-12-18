package ru.kansktc.week;

import android.content.Context;
import org.json.*;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;

final class TeacherTimetable {
    static final class Teacher {
        final String id;
        final String name;
        final List<JSONObject> lessons = new ArrayList<>();

        Teacher(String id, String name) {
            this.id = id;
            this.name = name;
        }
    }

    static final class Week {
        final List<Teacher> teachers;
        final int failedGroups;

        Week(List<Teacher> teachers, int failedGroups) {
            this.teachers = teachers;
            this.failedGroups = failedGroups;
        }
    }

    private static android.content.SharedPreferences cache(Context context) {
        return context.getSharedPreferences("teacher_timetable", Context.MODE_PRIVATE);
    }

    static Week cached(Context context, Date date) {
        String data = cache(context).getString(ScheduleStore.weekKey("", date), null);
        if (data == null) return null;
        try {
            JSONArray entries = new JSONArray(data);
            List<Teacher> teachers = new ArrayList<>();
            for (int i = 0; i < entries.length(); i++) {
                JSONObject entry = entries.getJSONObject(i);
                Teacher teacher = new Teacher(entry.getString("id"), entry.getString("name"));
                JSONArray lessons = entry.getJSONArray("lessons");
                for (int j = 0; j < lessons.length(); j++) teacher.lessons.add(lessons.getJSONObject(j));
                teachers.add(teacher);
            }
            return new Week(teachers, 0);
        } catch (JSONException invalidCache) {
            return null;
        }
    }

    static long cachedAt(Context context, Date date) {
        return cache(context).getLong(ScheduleStore.weekKey("", date) + ":time", 0);
    }

    static synchronized void refresh(Context context, Date date) throws Exception {
        long age = System.currentTimeMillis() - cachedAt(context, date);
        int minutes = Math.max(15, ScheduleStore.settings(context).getInt("syncMinutes", 5));
        if (age < 0 || age >= minutes * 60_000L) load(context, date);
    }

    static synchronized Week load(Context context, Date date) throws Exception {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        String key = ScheduleStore.weekKey("", date);
        JSONArray groups = ScheduleStore.request("getGroups", "");
        ExecutorService workers = Executors.newFixedThreadPool(5);
        List<Future<List<JSONObject>>> requests = new ArrayList<>();
        Map<String, Teacher> teachers = new HashMap<>();
        int failed = 0;
        try {
            for (int i = 0; i < groups.length(); i++) {
                JSONObject group = groups.optJSONObject(i);
                if (group == null || !group.optString("id").matches("[0-9]+")) continue;
                requests.add(workers.submit(() -> readGroup(context, date, group)));
            }
            for (Future<List<JSONObject>> request : requests) {
                try {
                    for (JSONObject item : request.get()) {
                        String id = item.optString("uid");
                        Teacher teacher = teachers.get(id);
                        if (teacher == null) {
                            teacher = new Teacher(id, item.optString("lastname").trim());
                            teachers.put(id, teacher);
                        }
                        teacher.lessons.add(item);
                    }
                } catch (ExecutionException unavailable) {
                    failed++;
                }
            }
        } finally {
            workers.shutdownNow();
        }
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        if (requests.isEmpty() || failed == requests.size()) throw new IOException("Teacher schedule unavailable");
        List<Teacher> sorted = new ArrayList<>(teachers.values());
        Collections.sort(sorted, (a, b) -> a.name.compareToIgnoreCase(b.name));
        for (Teacher teacher : sorted) {
            Collections.sort(teacher.lessons, (a, b) -> {
                int day = a.optString("date").compareTo(b.optString("date"));
                return day == 0 ? Integer.compare(a.optInt("lesson"), b.optInt("lesson")) : day;
            });
        }
        Week result = new Week(sorted, failed);
        if (failed == 0) {
            JSONArray entries = new JSONArray();
            for (Teacher teacher : sorted) {
                JSONObject entry = new JSONObject();
                entry.put("id", teacher.id);
                entry.put("name", teacher.name);
                entry.put("lessons", new JSONArray(teacher.lessons));
                entries.put(entry);
            }
            cache(context).edit().putString(key, entries.toString())
                .putLong(key + ":time", System.currentTimeMillis()).apply();
        }
        return result;
    }

    private static List<JSONObject> readGroup(Context context, Date date, JSONObject group) throws Exception {
        String id = group.optString("id");
        JSONArray days = ScheduleStore.cached(context, ScheduleStore.weekKey(id, date));
        if (days == null || !ScheduleStore.isFresh(context, ScheduleStore.weekKey(id, date), 5)) {
            days = ScheduleStore.request("getGroupTimetable",
                "group_id=" + id + "&date=" + ScheduleStore.date(date) + "&mode=week");
        }
        List<JSONObject> active = new ArrayList<>();
        for (int i = 0; i < days.length(); i++) {
            JSONObject day = days.optJSONObject(i);
            JSONArray slots = day == null ? null : day.optJSONArray("lessons");
            for (int s = 0; slots != null && s < slots.length(); s++) {
                JSONArray variants = slots.optJSONArray(s);
                if (variants == null) continue;
                String original = null;
                Set<String> previousRooms = new LinkedHashSet<>();
                for (int n = 0; n < variants.length(); n++) {
                    JSONObject lesson = variants.optJSONObject(n);
                    if (lesson != null && lesson.optInt("cancel") == 1 && !lesson.isNull("discipline")) {
                        original = lesson.optString("discipline");
                        String room = ScheduleStore.room(lesson);
                        if (!room.isEmpty()) previousRooms.add(room);
                    }
                }
                for (int n = 0; n < variants.length(); n++) {
                    JSONObject lesson = variants.optJSONObject(n);
                    if (lesson == null || lesson.optInt("cancel") == 1 || lesson.isNull("discipline")
                            || !lesson.optString("uid").matches("[0-9]+")
                            || lesson.isNull("lastname") || lesson.optString("lastname").trim().isEmpty()) continue;
                    JSONObject item = new JSONObject(lesson.toString());
                    item.put("date", day.optString("date"));
                    item.put("groupName", group.optString("name"));
                    if (original != null && !original.isEmpty()) {
                        item.put("replacementOf", original);
                        item.put("previousRooms", android.text.TextUtils.join(", ", previousRooms));
                    }
                    active.add(item);
                }
            }
        }
        return active;
    }
}

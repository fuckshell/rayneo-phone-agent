package com.zeyu.phoneai.assistant;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import org.json.JSONArray;
import org.json.JSONObject;

/** Text-only task inbox, shared by HTTP polling and the persistent relay. */
final class TaskNotifications {
    static final String ACTION = "com.zeyu.phoneai.assistant.TASK_NOTICE";
    private static final String CHANNEL = "phone-ai-task-results";

    static synchronized JSONArray inbox(Context context) {
        try {
            return new JSONArray(context.getSharedPreferences("task_notices", Context.MODE_PRIVATE)
                    .getString("inbox", "[]"));
        } catch (Exception error) { throw new IllegalStateException("Cannot read task inbox", error); }
    }

    static synchronized JSONArray acknowledgements(Context context) throws Exception {
        JSONArray saved = inbox(context), ids = new JSONArray();
        for (int i = 0; i < saved.length(); i++) ids.put(saved.getJSONObject(i).getString("id"));
        return ids;
    }

    /** A relay notice can precede the matching HTTP transcript, including across restarts. */
    static synchronized void fillTranscript(Context context, String session, String text) throws Exception {
        if (session.isEmpty() || session.startsWith("img-") || text.isEmpty() || text.length() > 2000) return;
        JSONArray saved = inbox(context);
        boolean changed = false;
        for (int i = 0; i < saved.length(); i++) {
            JSONObject notice = saved.getJSONObject(i);
            if (session.equals(notice.optString("session_id"))
                    && (notice.isNull("transcript") || notice.optString("transcript").trim().isEmpty())) {
                notice.put("transcript", text);
                changed = true;
            }
        }
        if (changed) {
            if (!context.getSharedPreferences("task_notices", Context.MODE_PRIVATE).edit()
                    .putString("inbox", saved.toString()).commit())
                throw new java.io.IOException("Cannot persist task transcript");
            context.sendBroadcast(new Intent(ACTION).setPackage(context.getPackageName()));
        }
    }

    static synchronized void receive(Context context, JSONArray incoming) throws Exception {
        if (incoming == null) { deliverPending(context); return; }
        SharedPreferences prefs = context.getSharedPreferences("task_notices", Context.MODE_PRIVATE);
        JSONArray saved = inbox(context);
        for (int n = 0; n < incoming.length(); n++) {
            JSONObject notice = incoming.getJSONObject(n);
            String id = notice.getString("id");
            boolean exists = false;
            for (int i = 0; i < saved.length(); i++)
                if (id.equals(saved.getJSONObject(i).optString("id")) ||
                        (!notice.optBoolean("terminal") && saved.getJSONObject(i).optBoolean("terminal")
                        && notice.optString("session_id").equals(saved.getJSONObject(i).optString("session_id")))) {
                    exists = true; break;
                }
            if (exists) {
                if (!notice.isNull("transcript"))
                    fillTranscript(context, notice.optString("session_id"), notice.optString("transcript").trim());
                saved = inbox(context);
                continue;
            }
            if (id.length() > 120 || notice.getString("text").length() > 17000)
                throw new IllegalArgumentException("Invalid task notice");
            JSONArray next = new JSONArray();
            for (int i = Math.max(0, saved.length() - 199); i < saved.length(); i++) next.put(saved.get(i));
            next.put(notice);
            // Never ACK before the complete text is safely stored on this phone.
            if (!prefs.edit().putString("inbox", next.toString()).commit())
                throw new java.io.IOException("Cannot persist task notice");
            saved = next;
            context.sendBroadcast(new Intent(ACTION).setPackage(context.getPackageName()));
        }
        deliverPending(context);
    }

    /** Delivery is a persistent queue separate from the server's storage ACK. */
    static synchronized void deliverPending(Context context) throws Exception {
        SharedPreferences prefs = context.getSharedPreferences("task_notices", Context.MODE_PRIVATE);
        JSONArray saved = inbox(context);
        for (int i = 0; i < saved.length(); i++) {
            JSONObject notice = saved.getJSONObject(i);
            String id = notice.getString("id");
            if (!notice.optBoolean("terminal")) {
                boolean superseded = false;
                for (int j = 0; j < saved.length(); j++)
                    if (saved.getJSONObject(j).optBoolean("terminal") && notice.optString("session_id")
                            .equals(saved.getJSONObject(j).optString("session_id"))) { superseded = true; break; }
                if (superseded) continue;
            }
            try {
                if (!prefs.getBoolean("pet:" + id, false) && presentPet(context, notice))
                    if (!prefs.edit().putBoolean("pet:" + id, true).commit())
                        throw new java.io.IOException("Cannot checkpoint pet notice");
                if (!prefs.getBoolean("system:" + id, false) && presentSystem(context, notice))
                    if (!prefs.edit().putBoolean("system:" + id, true).commit())
                        throw new java.io.IOException("Cannot checkpoint system notice");
            } catch (Exception error) {
                android.util.Log.w("PhoneAI.Tasks", "notice_ui_retry:" + error.getClass().getSimpleName());
            }
        }
    }

    private static String bubble(JSONObject notice) {
        boolean terminal = notice.optBoolean("terminal");
        boolean success = notice.optBoolean("success");
        return terminal ? (success ? "鲸鲸回来啦，结果收好了～双击我看看" : "鲸鲸遇到点状况，双击我看看吧")
                : "还没忙完，鲸鲸再潜一会儿～好了叫你";
    }

    private static boolean presentPet(Context context, JSONObject notice) throws Exception {
        return PetOverlayService.queueTaskMessage(context, bubble(notice), notice.optBoolean("success"),
                notice.optBoolean("terminal"), notice.getString("id"));
    }

    private static boolean presentSystem(Context context, JSONObject notice) throws Exception {
        boolean terminal = notice.optBoolean("terminal");
        String bubble = bubble(notice);
        NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null || (Build.VERSION.SDK_INT >= 24 && !manager.areNotificationsEnabled())) return false;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel channel = new NotificationChannel(CHANNEL, "鲸鲸任务进度与结果", NotificationManager.IMPORTANCE_DEFAULT);
            channel.setSound(null, null); // The pet supplies the existing completion sound.
            manager.createNotificationChannel(channel);
            if (manager.getNotificationChannel(CHANNEL).getImportance() == NotificationManager.IMPORTANCE_NONE) return false;
        }
        PendingIntent open = PendingIntent.getActivity(context, 82,
                new Intent(context, PhoneAssistantActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(context, CHANNEL)
                : new Notification.Builder(context);
        builder.setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle(terminal ? "鲸鲸带回任务结果啦" : "鲸鲸还在处理中")
                .setContentText(bubble).setStyle(new Notification.BigTextStyle().bigText(notice.getString("text")))
                .setContentIntent(open).setOnlyAlertOnce(true).setAutoCancel(true).setVisibility(Notification.VISIBILITY_PRIVATE);
        manager.notify("task:" + notice.getString("session_id"), 82, builder.build());
        return true;
    }
}

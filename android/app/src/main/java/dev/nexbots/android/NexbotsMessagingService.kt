package dev.nexbots.android

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import androidx.core.app.NotificationCompat
import java.util.UUID
import androidx.core.content.ContextCompat
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

/** Data-only private pushes can be checked against the current local account
 * before displaying. Never start the microphone or answer without a user tap. */
class NexbotsMessagingService : FirebaseMessagingService() {
    companion object {
        fun soundChannel(context: Context, kind:String):String {
            val call=kind=="call"
            val prefs=context.getSharedPreferences("nexbots_device",Context.MODE_PRIVATE)
            val raw=prefs.getString(kind+"_sound",null)
            val id="nexbots_"+(if(call)"calls" else "messages")+"_v2_"+(raw?:"default").hashCode().toUInt().toString(16)
            val type=if(call)RingtoneManager.TYPE_RINGTONE else RingtoneManager.TYPE_NOTIFICATION
            val uri=if(raw==null)RingtoneManager.getDefaultUri(type) else if(raw.isBlank())null else android.net.Uri.parse(raw)
            val mgr=context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel=NotificationChannel(id,if(call)"المكالمات الواردة" else "الرسائل الخاصة",NotificationManager.IMPORTANCE_HIGH)
            channel.enableVibration(true)
            channel.setSound(uri,AudioAttributes.Builder().setUsage(if(call)AudioAttributes.USAGE_NOTIFICATION_RINGTONE else AudioAttributes.USAGE_NOTIFICATION).build())
            channel.lockscreenVisibility=android.app.Notification.VISIBILITY_PRIVATE
            mgr.createNotificationChannel(channel)
            return id
        }
        fun ensureCallChannel(context: Context) {
            val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel("nexbots_calls", "المكالمات الواردة", NotificationManager.IMPORTANCE_HIGH)
            channel.description = "تنبيه عند وصول مكالمة صوتية خاصة"
            channel.enableVibration(true)
            channel.setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE),
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).build())
            channel.lockscreenVisibility = android.app.Notification.VISIBILITY_PRIVATE
            mgr.createNotificationChannel(channel)
        }
    }
    override fun onNewToken(token: String) {
        getSharedPreferences("nexbots_android", MODE_PRIVATE).edit().putString("fcm_token", token).apply()
    }
    override fun onMessageReceived(message: RemoteMessage) {
        val data = message.data
        val type = data["type"].orEmpty()
        val isCall = type == "voice-call"
        val isMessage = type == "private"
        val privatePush = isCall || isMessage
        val uid = getSharedPreferences("nexbots_android", MODE_PRIVATE).getString("push_uid", "").orEmpty()
        if (privatePush && (uid.isBlank() || data["recipientUid"] != uid)) return
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val ttl = if (isCall) (data["expiresAt"]?.toLongOrNull() ?: return) - System.currentTimeMillis() else 0L
        if (isCall && ttl <= 0) return
        val channel = when { isCall -> soundChannel(this,"call"); isMessage -> soundChannel(this,"message"); else -> "nexbots_announcements" }
        val mgr = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        ensureCallChannel(this)
        if (!isCall && !isMessage) mgr.createNotificationChannel(NotificationChannel(channel, if (isMessage) "الرسائل الخاصة" else "الإعلانات", if (isMessage) NotificationManager.IMPORTANCE_HIGH else NotificationManager.IMPORTANCE_DEFAULT))
        val threadId = data["threadId"].orEmpty()
        val destination = if (privatePush && Regex("[A-Za-z0-9_-]{1,80}").matches(threadId)) "/private/t/$threadId" else if (privatePush) "/private" else "/explore"
        val callId = data["callId"].orEmpty()
        if (isCall && !Regex("[0-9a-fA-F-]{36}").matches(callId)) return
        val id = (System.nanoTime() % Int.MAX_VALUE).toInt()
        val intent = Intent(this, MainActivity::class.java).putExtra("path", destination)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val pending = PendingIntent.getActivity(this, id, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val title = (data["title"] ?: message.notification?.title ?: "NEXBOTS").take(100)
        val body = (data["body"] ?: message.notification?.body ?: "لديك إشعار جديد").take(400)
        val publicNotice = NotificationCompat.Builder(this, channel).setSmallIcon(R.drawable.ic_stat_nexbots)
            .setContentTitle("NEXBOTS").setContentText(if (isCall) "مكالمة صوتية واردة" else "لديك إشعار جديد").build()
        val builder = NotificationCompat.Builder(this, channel)
            .setSmallIcon(R.drawable.ic_stat_nexbots).setContentTitle(title).setContentText(body)
            .setAutoCancel(true).setContentIntent(pending).setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicNotice)
            .setPriority(if (privatePush) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_DEFAULT)
        if (isCall) {
            val caller = data["callerName"]?.take(80)?.takeIf { it.isNotBlank() } ?: "عضو NEXBOTS"
            val expires = data["expiresAt"]?.toLongOrNull() ?: return
            val nonce = UUID.randomUUID().toString()
            getSharedPreferences("nexbots_android", MODE_PRIVATE).edit()
                .putString("call_action_id", callId).putString("call_action_nonce", nonce)
                .putLong("call_action_expires", expires).apply()
            fun actionIntent(action: String): PendingIntent {
                val target = Intent(this, MainActivity::class.java)
                    .setAction("dev.nexbots.android.CALL_" + action + "_" + callId)
                    .putExtra("path", destination).putExtra("nx_call_action", action)
                    .putExtra("nx_call_id", callId).putExtra("nx_call_nonce", nonce)
                    .putExtra("nx_call_uid", uid).putExtra("nx_call_expires", expires)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                return PendingIntent.getActivity(this, id, target, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            }
            val answer = actionIntent("answer")
            val decline = actionIntent("decline")
            builder.setContentTitle(caller).setContentText("مكالمة صوتية واردة")
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setTimeoutAfter(ttl.coerceAtMost(70000L))
            // Standard high-priority notification actions are compatible with OEMs
            // that suppress CallStyle notifications from non-Telecom applications.
            builder.setStyle(NotificationCompat.BigTextStyle().bigText("مكالمة صوتية واردة"))
                .addAction(R.drawable.ic_stat_nexbots, "رد", answer)
                .addAction(R.drawable.ic_stat_nexbots, "رفض", decline)
            // Use the same notification channel, honoring the user's settings.
            mgr.notify("call:$callId", 1, builder.build())
        } else {
            if (isMessage) builder.setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            mgr.notify(id, builder.build())
        }
    }
}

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
import androidx.core.content.ContextCompat
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

/** Data-only private pushes can be checked against the current local account
 * before displaying. Never start the microphone or answer without a user tap. */
class NexbotsMessagingService : FirebaseMessagingService() {
    companion object {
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
        val channel = when { isCall -> "nexbots_calls"; isMessage -> "nexbots_messages"; else -> "nexbots_announcements" }
        val mgr = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        ensureCallChannel(this)
        if (!isCall) mgr.createNotificationChannel(NotificationChannel(channel, if (isMessage) "الرسائل الخاصة" else "الإعلانات", if (isMessage) NotificationManager.IMPORTANCE_HIGH else NotificationManager.IMPORTANCE_DEFAULT))
        val threadId = data["threadId"].orEmpty()
        val destination = if (privatePush && Regex("[A-Za-z0-9_-]{1,80}").matches(threadId)) "/private/t/$threadId" else if (privatePush) "/private" else "/explore"
        val id = if (isCall) data["callId"].orEmpty().hashCode() else (System.nanoTime() % Int.MAX_VALUE).toInt()
        val intent = Intent(this, MainActivity::class.java).putExtra("path", destination)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val pending = PendingIntent.getActivity(this, id, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val title = (data["title"] ?: message.notification?.title ?: "NEXBOTS").take(100)
        val body = (data["body"] ?: message.notification?.body ?: "لديك إشعار جديد").take(180)
        val builder = NotificationCompat.Builder(this, channel)
            .setSmallIcon(R.drawable.ic_stat_nexbots).setContentTitle(title).setContentText(body)
            .setAutoCancel(true).setContentIntent(pending).setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPriority(if (privatePush) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_DEFAULT)
        if (isCall) {
            builder.setCategory(NotificationCompat.CATEGORY_CALL)
                .setTimeoutAfter(ttl.coerceAtMost(70000L))
                .addAction(R.drawable.ic_stat_nexbots, "فتح المكالمة والرد", pending)
        } else if (isMessage) builder.setCategory(NotificationCompat.CATEGORY_MESSAGE)
        mgr.notify(id, builder.build())
    }
}

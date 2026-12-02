/* SPDX-License-Identifier: Apache-2.0 */
package com.wireguard.android.activity

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ResultReceiver
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.wireguard.android.R
import com.wireguard.android.turn.VkAccountStore
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/** One interactive login at a time; the session crosses processes only over a private Binder. */
internal object VkAccountCoordinator {
    const val CANCEL_ACTION = "com.rabbithole.VK_LOGIN_CANCEL"
    private const val NOTIFICATION_ID = 0xCA72
    private const val CHANNEL_ID = "vk_account_required"
    private val gate = Semaphore(1)
    private val stateLock = Any()
    private var epoch = 0L
    @Volatile private var pending: CompletableFuture<String>? = null

    // Must run on an IO thread: a user may need several minutes to enter an OTP.
    fun obtain(context: Context): String {
        val store = VkAccountStore(context)
        store.load()?.let { return VkAccountStore.encode(it) }
        try { gate.acquire() } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return ""
        }
        val result = CompletableFuture<String>()
        val closed = CompletableFuture<Unit>()
        var loginRequested = false
        val id = UUID.randomUUID().toString()
        val generation = synchronized(stateLock) { epoch }
        try {
            store.load()?.let { return VkAccountStore.encode(it) }
            pending = result
            loginRequested = true
            val receiver = object : ResultReceiver(Handler(Looper.getMainLooper())) {
                override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                    if (resultCode == 3) { closed.complete(Unit); return }
                    if (resultCode == 2) {
                        val stage = resultData?.getString("stage").orEmpty().takeIf {
                            it in setOf("opened", "page_finished", "network_error", "http_error", "session_ready", "closed")
                        } ?: return
                        val host = resultData?.getString("host").orEmpty().takeIf { it.matches(Regex("[a-zA-Z0-9.-]{0,253}")) }.orEmpty()
                        Log.i("WireGuard/VkAccount", "VK login: stage=$stage, host=$host, code=${resultData?.getInt("code", 0)}")
                        return
                    }
                    result.complete(if (resultCode == 1) resultData?.getString("session").orEmpty() else "")
                }
            }
            val activity = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) VkIsolatedLoginActivity::class.java else VkLoginActivity::class.java
            val intent = Intent(context, activity).putExtra("request_id", id).putExtra("receiver", receiver)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
            showNotification(context, intent)
            Handler(Looper.getMainLooper()).post {
                if (!result.isDone) runCatching { context.startActivity(intent) }.onFailure {
                    Log.w("WireGuard/VkAccount", "Open the VK sign-in notification to continue")
                }
            }
            val raw = result.get(10, TimeUnit.MINUTES)
            if (raw.isEmpty()) return ""
            val session = VkAccountStore.decode(raw)
            if (!session.isUsable()) return ""
            synchronized(stateLock) {
                check(epoch == generation) { "VK sign-in was cancelled" }
                store.save(session)
            }
            Log.i("WireGuard/VkAccount", "VK sign-in completed; session saved in protected storage")
            return VkAccountStore.encode(session)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return ""
        } catch (_: Exception) {
            Log.w("WireGuard/VkAccount", "VK sign-in cancelled, timed out, or could not be saved")
            return ""
        } finally {
            pending = null
            result.complete("")
            context.sendBroadcast(Intent(CANCEL_ACTION).setPackage(context.packageName).putExtra("request_id", id))
            NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
            if (loginRequested) {
                try { closed.get(5, TimeUnit.SECONDS) } catch (_: Exception) {
                    // A failed Activity launch or a dead browser must not hold the login gate.
                }
            }
            gate.release()
        }
    }

    fun cancelActive() { pending?.complete("") }

    fun clearSession(context: Context) = synchronized(stateLock) {
        epoch++
        cancelActive()
        VkAccountStore(context).clear()
    }

    private fun showNotification(context: Context, intent: Intent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL_ID, context.getString(R.string.vk_account_title), NotificationManager.IMPORTANCE_HIGH),
            )
        }
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tile).setContentTitle(context.getString(R.string.vk_account_login_required))
            .setContentText(context.getString(R.string.vk_account_notification))
            .setContentIntent(PendingIntent.getActivity(context, NOTIFICATION_ID, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setOngoing(true).setOnlyAlertOnce(true)
            .setTimeoutAfter(TimeUnit.MINUTES.toMillis(10)).build()
        try { NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification) } catch (_: SecurityException) {
            // Foreground sign-in still works without notification permission.
        }
    }
}

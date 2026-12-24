package dev.namnv.rexc.alerts

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.os.Build
import androidx.core.content.ContextCompat
import dev.namnv.rexc.MainActivity
import dev.namnv.rexc.R
import uniffi.rexc_ffi.Alert
import uniffi.rexc_ffi.AlertKind

/** System notifications for programs that need you, finished, or failed. */
object Notifications {
  private const val NEEDS_YOU = "needs_you"
  private const val UPDATES = "updates"
  private const val FINISHED = "finished"
  private const val SENT_TIMEOUT_MS = 4_000L

  // The names and descriptions are what the system's notification settings page shows; they are
  // read there by a Chinese-speaking user, so they are in Chinese. A channel's name and
  // description can still be updated by re-creating it; its importance cannot.
  fun ensureChannels(context: Context) {
    val nm = context.getSystemService(NotificationManager::class.java)
    nm.createNotificationChannel(
      NotificationChannel(NEEDS_YOU, "需要你处理", NotificationManager.IMPORTANCE_HIGH).apply {
        description = "有程序正在等待你的回答"
      },
    )
    nm.createNotificationChannel(
      NotificationChannel(UPDATES, "失败与其他更新", NotificationManager.IMPORTANCE_DEFAULT),
    )
    // Finishing is good news, not an interruption: it shows up without sound or a heads-up.
    nm.createNotificationChannel(
      NotificationChannel(FINISHED, "已完成", NotificationManager.IMPORTANCE_LOW),
    )
  }

  /**
   * With [appLock] on, the alert is hidden from the lock screen (it still sounds) and shows once the
   * phone is unlocked; its actions need an unlocked phone, so below Android 12, which can't require
   * that, it gets none. The Rex session's name takes the title: it is the name the user gave the
   * conversation and never changes. The pane's program title is rewritten by the agent every turn
   * ("查微信输入法的问题"), so it describes the work and moves into the text, below the session.
   */
  fun show(context: Context, alert: Alert, hosts: Int, appLock: Boolean) {
    if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
      PackageManager.PERMISSION_GRANTED
    ) {
      return
    }
    val blocked = alert.kind is AlertKind.Blocked
    // Below Android 12 an action can't require an unlocked phone, so with the app lock on there are none.
    val withActions = blocked && (!appLock || Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
    val intent = Intent(context, MainActivity::class.java).apply {
      flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
      putExtra(MainActivity.EXTRA_HOST, alert.hostId)
      putExtra(MainActivity.EXTRA_SESSION, alert.sessionId)
      putExtra(MainActivity.EXTRA_BLOCK, alert.blockId)
      putExtra(MainActivity.EXTRA_APP, alert.app)
      putExtra(MainActivity.EXTRA_BLOCK_LABEL, alert.blockLabel)
      putExtra(MainActivity.EXTRA_BLOCK_TITLE, alert.blockTitle)
      putExtra(MainActivity.EXTRA_SESSION_LABEL, alert.sessionLabel)
      putExtra(MainActivity.EXTRA_WINDOW_LABEL, alert.windowLabel)
    }
    val id = alert.blockId.hashCode()
    val pi = PendingIntent.getActivity(
      context,
      id,
      intent,
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
    // The pane's program title leads only when the session has no name to show instead.
    val name = alert.blockTitle?.takeIf { it.isNotBlank() } ?: alert.blockLabel.takeIf { it.isNotBlank() }
    val session = alert.sessionLabel.ifBlank { alert.windowLabel }.takeIf { it.isNotBlank() }
    val head = session ?: name
    // The server only earns a line when there is more than one; its tailnet domain never does.
    val server = alert.hostName.substringBefore('.').takeIf { hosts > 1 && it.isNotBlank() }
    val where = listOfNotNull(session, server).joinToString(" · ")
    val place = listOfNotNull(name, where.takeIf { it.isNotBlank() }).joinToString(" · ")
    val action = alert.title.takeIf { it.isNotBlank() }
    // How the work is going (the agent's rolling subject) is context here, not the headline.
    val text = listOfNotNull(name?.takeIf { it != head }, action, alert.body.takeIf { it.isNotBlank() })
      .joinToString(" · ")
      .ifBlank { place }
    val n = Notification.Builder(context, channelFor(alert.kind))
      .setSmallIcon(R.drawable.ic_notification)
      .setContentTitle(head ?: alert.title)
      .setContentText(text)
      .setSubText(place.takeIf { it.isNotBlank() })
      .setStyle(Notification.BigTextStyle().bigText(expanded(alert, head, name, where)))
      .setContentIntent(pi)
      .setAutoCancel(true)
      .setCategory(if (blocked) Notification.CATEGORY_CALL else Notification.CATEGORY_STATUS)
      .setGroup(alert.hostId)
      .setGroupAlertBehavior(Notification.GROUP_ALERT_CHILDREN)
      .apply { if (withActions) addActions(context, alert, id, name, appLock) }
      .hiddenWhenLocked(appLock)
      .build()
    val nm = context.getSystemService(NotificationManager::class.java)
    nm.notify(id, n)
    nm.notify(
      alert.hostId.hashCode(),
      groupSummary(context, alert).hiddenWhenLocked(appLock).build(),
    )
  }

  /** What the expanded notice says: the session, the pane and its work, then what happened and what it asks. */
  private fun expanded(alert: Alert, head: String?, name: String?, where: String): String = listOfNotNull(
    head,
    name?.takeIf { it != head },
    where.takeIf { it.isNotBlank() },
    alert.title.takeIf { it.isNotBlank() && it != head && it != name },
    alert.body.takeIf { it.isNotBlank() },
  ).distinct().joinToString("\n")

  private fun channelFor(kind: AlertKind): String = when (kind) {
    is AlertKind.Blocked -> NEEDS_YOU
    AlertKind.Done -> FINISHED
    AlertKind.Error, AlertKind.Notification -> UPDATES
  }

  /**
   * With the app lock on, off the lock screen entirely: Android redacts a private notification only
   * when the user turned off sensitive content system-wide, which is not the default.
   */
  private fun Notification.Builder.hiddenWhenLocked(appLock: Boolean): Notification.Builder =
    apply { if (appLock) setVisibility(Notification.VISIBILITY_SECRET) }

  /** One bundle per host; its own sound is off so only the alerts inside it make noise. */
  private fun groupSummary(context: Context, alert: Alert): Notification.Builder =
    Notification.Builder(context, UPDATES)
      .setSmallIcon(R.drawable.ic_notification)
      .setContentTitle(alert.hostName)
      .setGroup(alert.hostId)
      .setGroupSummary(true)
      .setGroupAlertBehavior(Notification.GROUP_ALERT_CHILDREN)
      .setAutoCancel(true)

  /** Reply is the open question; the quick buttons answer a permission prompt in one tap. */
  private fun Notification.Builder.addActions(
    context: Context,
    alert: Alert,
    id: Int,
    pane: String?,
    appLock: Boolean,
  ) {
    val (rare, common) = quickActionsFor(alert.kind).partition { it.raw }
    val add = { action: Notification.Action.Builder ->
      if (appLock && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) action.setAuthenticationRequired(true)
      addAction(action.build())
    }
    // Android shows three actions: Reply stays among them and the rarely needed Esc goes last.
    common.forEach { add(quickAction(context, alert, id, it)) }
    // A question is answered by picking one of its options in the app, not by typing free
    // text into the pane, which selects nothing: it gets no reply field, and the tap opens it.
    if (!isQuestion(alert.kind)) add(replyAction(context, alert, id, pane))
    rare.forEach { add(quickAction(context, alert, id, it)) }
  }

  /** An agent's question (AskUserQuestion): its answer is a choice, not a line of text. */
  private fun isQuestion(kind: AlertKind): Boolean = kind is AlertKind.Blocked && kind.kind == "question"

  /** Inline text that [ReplyReceiver] types into the pane, followed by Enter. */
  private fun quickAction(context: Context, alert: Alert, id: Int, action: QuickAction): Notification.Action.Builder {
    val intent = Intent(context, ReplyReceiver::class.java).apply {
      putExtra(MainActivity.EXTRA_HOST, alert.hostId)
      putExtra(MainActivity.EXTRA_SESSION, alert.sessionId)
      putExtra(MainActivity.EXTRA_BLOCK, alert.blockId)
      putExtra(ReplyReceiver.EXTRA_ID, id)
      putExtra(ReplyReceiver.EXTRA_TEXT, action.text)
      putExtra(ReplyReceiver.EXTRA_RAW, action.raw)
      putExtra(ReplyReceiver.EXTRA_LABEL, action.label)
      putPrompt(alert.kind)
    }
    // Extras do not tell intents apart, so the request code has to.
    val pi = PendingIntent.getBroadcast(
      context,
      id * QuickAction.entries.size + action.ordinal,
      intent,
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
    return Notification.Action.Builder(Icon.createWithResource(context, R.drawable.ic_notification), action.label, pi)
  }

  private fun replyAction(context: Context, alert: Alert, id: Int, pane: String?): Notification.Action.Builder {
    val intent = Intent(context, ReplyReceiver::class.java).apply {
      putExtra(MainActivity.EXTRA_HOST, alert.hostId)
      putExtra(MainActivity.EXTRA_SESSION, alert.sessionId)
      putExtra(MainActivity.EXTRA_BLOCK, alert.blockId)
      putExtra(ReplyReceiver.EXTRA_ID, id)
      putPrompt(alert.kind)
    }
    // Mutable: the system fills the typed text into the intent.
    val pi = PendingIntent.getBroadcast(
      context,
      id,
      intent,
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
    )
    return Notification.Action.Builder(Icon.createWithResource(context, R.drawable.ic_notification), "回复", pi)
      .addRemoteInput(
        RemoteInput.Builder(ReplyReceiver.KEY_REPLY).setLabel("输入到 ${pane ?: alert.title}").build(),
      )
      .setAllowGeneratedReplies(false)
  }

  /** What a reply answers, so [ReplyReceiver] can refuse it once the prompt has moved on. */
  private fun Intent.putPrompt(kind: AlertKind) {
    if (kind !is AlertKind.Blocked) return
    putExtra(ReplyReceiver.EXTRA_PROMPT_KIND, kind.kind)
    putExtra(ReplyReceiver.EXTRA_PROMPT_MESSAGE, kind.message)
  }

  /**
   * Replaces a replied-to notification: Android keeps the reply field spinning until it changes.
   * It shows the reply, so with [appLock] on it stays off the lock screen, like the alert it replaces.
   */
  fun replied(context: Context, id: Int, text: String, error: String?, appLock: Boolean) {
    val n = Notification.Builder(context, UPDATES)
      .setSmallIcon(R.drawable.ic_notification)
      .setContentTitle(if (error == null) "已发送" else "发送失败")
      .setContentText(if (error == null) text else "$text — $error")
      .setTimeoutAfter(if (error == null) SENT_TIMEOUT_MS else 0)
      .setOnlyAlertOnce(true)
      .setAutoCancel(true)
      .hiddenWhenLocked(appLock)
      .build()
    context.getSystemService(NotificationManager::class.java).notify(id, n)
  }

  /** Replaces a notification whose prompt was gone by the time the reply went out: nothing was typed. */
  fun notWaiting(context: Context, id: Int, text: String, message: String?, appLock: Boolean) {
    val n = Notification.Builder(context, UPDATES)
      .setSmallIcon(R.drawable.ic_notification)
      .setContentTitle(message ?: "已不再等待 — 回复未发送")
      .setContentText(text)
      .setOnlyAlertOnce(true)
      .setAutoCancel(true)
      .hiddenWhenLocked(appLock)
      .build()
    context.getSystemService(NotificationManager::class.java).notify(id, n)
  }

  /** Dismisses the alerts when the app comes back on screen. */
  fun clearAlerts(context: Context) {
    val nm = context.getSystemService(NotificationManager::class.java)
    nm.activeNotifications.forEach { nm.cancel(it.id) }
  }
}

package dev.namnv.rexc.data

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Trace
import dagger.Lazy
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.namnv.rexc.BuildConfig
import dev.namnv.rexc.alerts.BatteryOptimization
import dev.namnv.rexc.alerts.Notifications
import dev.namnv.rexc.alerts.RexTileService
import dev.namnv.rexc.core.dispatcher.AppCoroutineDispatchers
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import uniffi.rexc_ffi.Event
import uniffi.rexc_ffi.Host
import uniffi.rexc_ffi.InboxItem
import uniffi.rexc_ffi.Rexc
import uniffi.rexc_ffi.RexcException
import uniffi.rexc_ffi.RexcListener
import uniffi.rexc_ffi.TerminalTheme

/**
 * The one door to the Rust engine. The engine owns protocol, reconnects,
 * terminal emulation and ownership; this class turns its callbacks into flows
 * and runs its blocking calls off the main thread.
 */
@Singleton
@Suppress("TooManyFunctions") // the app's whole engine surface: one facade, not a grab bag
class EngineRepository @Inject constructor(
  @ApplicationContext private val context: Context,
  private val dispatchers: AppCoroutineDispatchers,
  /** Lazy: built off the main thread, to read the app lock on alerts and follow the terminal theme. */
  private val settings: Lazy<SettingsRepository>,
) {
  private val scope = CoroutineScope(SupervisorJob() + dispatchers.default)

  private val _hosts = MutableStateFlow<ImmutableList<Host>>(persistentListOf())
  val hosts: StateFlow<ImmutableList<Host>> = _hosts.asStateFlow()

  private val _inbox = MutableStateFlow<ImmutableList<InboxItem>>(persistentListOf())
  val inbox: StateFlow<ImmutableList<InboxItem>> = _inbox.asStateFlow()

  /** Every engine event. Frame events are pull-based, so dropping an old one loses nothing. */
  private val _events =
    MutableSharedFlow<Event>(extraBufferCapacity = 256, onBufferOverflow = BufferOverflow.DROP_OLDEST)
  val events: SharedFlow<Event> = _events.asSharedFlow()

  private val _needsBatteryExemption = MutableStateFlow(false)

  /** Some host wants background alerts but Android may still freeze the app: worth asking for the exemption. */
  val needsBatteryExemption: StateFlow<Boolean> = _needsBatteryExemption.asStateFlow()

  // A process starts to show a screen, so it counts as foreground until the lifecycle says
  // otherwise: starting the alert service from init and stopping it again on the first
  // onStart (a few milliseconds later) left a foreground service that never called
  // startForeground, which Android kills the process for.
  @Volatile
  var inForeground: Boolean = true

  // Built here, on the main thread: loading the native library and the saved state takes about 10 ms on the bench
  // emulator. Built in the background it took 26 ms, competing with the starting activity, which then waited for it,
  // so a cold start with profiles gained nothing. Traced as rexc.engine for startup traces.
  private val engine: Rexc = run {
    Trace.beginSection("rexc.engine")
    try {
      Rexc(
        context.filesDir.absolutePath,
        BuildConfig.VERSION_NAME,
        "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
        object : RexcListener {
          override fun onEvent(event: Event) = dispatch(event)
        },
      )
    } finally {
      Trace.endSection()
    }
  }

  /** The built-in terminal themes, for the pickers. Parsed once from the engine's bundled files. */
  val terminalThemes: ImmutableList<TerminalTheme> by lazy { engine.terminalThemes().toImmutableList() }

  /**
   * The theme the desktop client last set on a host's terminals. It arrives on a terminal's
   * data stream, so it fills in once a terminal has been opened; the last one seen is kept on
   * disk so the app still wears it after a restart. "Terminal colors" wears it when no
   * built-in theme is picked.
   */
  private val _desktopTheme = MutableStateFlow<TerminalTheme?>(null)
  val desktopTheme: StateFlow<TerminalTheme?> = _desktopTheme.asStateFlow()

  /** Refreshes are coalesced: terminal frames arrive at the display's rate, a theme changes rarely. */
  private val desktopThemeTicks =
    MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

  internal fun refreshDesktopTheme() {
    desktopThemeTicks.tryEmit(Unit)
  }

  private suspend fun readDesktopTheme() {
    // Let a burst of terminal events settle before the (cheap) engine reads.
    delay(DESKTOP_THEME_SETTLE_MS)
    val known = _hosts.value.mapNotNull { host ->
      runCatching { engine.desktopTheme(host.hostId) }.getOrNull()
    }
    // The first host whose terminals have reported a theme is the desktop's own palette;
    // hosts all draw with the same client theme, so any of them answers for the rest.
    val theme = known.firstOrNull() ?: return
    _desktopTheme.value = theme
    saveDesktopTheme(theme)
  }

  /** The desktop's colors survive a restart: kept as four ints per save, read back on start. */
  private fun loadDesktopTheme(): TerminalTheme? {
    val prefs = context.getSharedPreferences(DESKTOP_THEME_PREFS, Context.MODE_PRIVATE)
    if (!prefs.contains(DESKTOP_THEME_BACKGROUND)) return null
    val size = prefs.getInt(DESKTOP_THEME_PALETTE_SIZE, 0)
    val palette = (0 until size).map { prefs.getInt("${DESKTOP_THEME_PALETTE}$it", 0).toUInt() }
    return TerminalTheme(
      name = "Desktop",
      background = prefs.getInt(DESKTOP_THEME_BACKGROUND, 0).toUInt(),
      foreground = prefs.getInt(DESKTOP_THEME_FOREGROUND, 0).toUInt(),
      palette = palette,
    )
  }

  private fun saveDesktopTheme(theme: TerminalTheme) {
    context.getSharedPreferences(DESKTOP_THEME_PREFS, Context.MODE_PRIVATE).edit().apply {
      putInt(DESKTOP_THEME_BACKGROUND, theme.background.toInt())
      putInt(DESKTOP_THEME_FOREGROUND, theme.foreground.toInt())
      putInt(DESKTOP_THEME_PALETTE_SIZE, theme.palette.size)
      theme.palette.forEachIndexed { i, color -> putInt("$DESKTOP_THEME_PALETTE$i", color.toInt()) }
      apply()
    }
  }

  init {
    _desktopTheme.value = loadDesktopTheme()
    refresh()
    refreshDesktopTheme()
    scope.launch { desktopThemeTicks.collectLatest { readDesktopTheme() } }
    NetworkWatcher(context, ::onNetworkChanged).start()
    // The app-wide terminal theme: handed over at start and on every change; open terminals follow.
    scope.launch {
      settings.get().settings.map { it.terminalTheme }.distinctUntilChanged().collect { engine.setTerminalTheme(it) }
    }
  }

  /** A new default network: skip the reconnect backoff, and check that connections that look open still are. */
  private fun onNetworkChanged() {
    if (inForeground) connectAll() else connectWatched()
    engine.networkChanged()
  }

  /**
   * The built-in tailnet node has just come up (after a network change or a cold start). A host
   * dialed while the node was still starting failed and sits in its backoff — up to half a
   * minute between tries; this retries at once, so the phone is back a few seconds after the
   * node is, not after the backoff runs out.
   */
  fun tailnetReady() = onNetworkChanged()

  private fun dispatch(event: Event) {
    when (event) {
      is Event.Hosts, is Event.Host -> {
        refresh()
        // A host can report the desktop's terminal theme when its stream resumes.
        refreshDesktopTheme()
      }
      // A terminal's theme arrives with its stream: when one changes, the desktop palette may
      // just have become readable (or changed), so the app-wide "Terminal colors" is refreshed.
      is Event.Terminal -> refreshDesktopTheme()
      // Alerts reach the phone whether or not the app is on screen: a notification is the
      // one place they are impossible to miss. The mark stays on the pane's row until its
      // conversation is opened, so opening the app from the icon still shows what spoke.
      is Event.Alert -> {
        markUnread(event.alert.hostId, event.alert.blockId)
        Notifications.show(context, event.alert, _hosts.value.size, appLock)
      }
      is Event.Clipboard -> scope.launch(dispatchers.main) {
        context.getSystemService(
          ClipboardManager::class.java,
        ).setPrimaryClip(ClipData.newPlainText("Terminal", event.text))
      }
      // Chats are pulled by their screen through [chatEvents]/[paneChatEvents]; nothing app-wide here.
      is Event.Chat, is Event.PaneChat, is Event.Terminal, is Event.TerminalState, is Event.OpenUrl,
      is Event.Bell,
      -> Unit
    }
    _events.tryEmit(event)
  }

  private fun refresh() {
    scope.launch {
      _hosts.value = engine.allHosts().toImmutableList()
      _inbox.value = engine.inbox().toImmutableList()
      RexTileService.sync(context, _inbox.value)
      updateBatteryHint()
    }
  }

  /**
   * Panes whose conversation spoke since it was last opened, keyed `host/block`. A pane gets a
   * mark on every alert (a question, a finished turn) and loses it when its conversation opens;
   * kept on disk so opening the app from the icon still shows which sessions wrote.
   */
  private val _unread = MutableStateFlow(loadUnread())
  val unreadBlocks: StateFlow<Set<String>> = _unread.asStateFlow()

  private fun markUnread(hostId: String, blockId: String) {
    val key = unreadKey(hostId, blockId)
    if (key in _unread.value) return
    val marks = _unread.value + key
    _unread.value = marks
    saveUnread(marks)
  }

  /** The pane's conversation was opened: its row drops the mark. */
  fun markRead(hostId: String, blockId: String) {
    val key = unreadKey(hostId, blockId)
    if (key !in _unread.value) return
    val marks = _unread.value - key
    _unread.value = marks
    saveUnread(marks)
  }

  private fun loadUnread(): Set<String> = context.getSharedPreferences(UNREAD_PREFS, Context.MODE_PRIVATE)
    .getStringSet(UNREAD_KEY, emptySet())?.toSet() ?: emptySet()

  private fun saveUnread(marks: Set<String>) {
    context.getSharedPreferences(UNREAD_PREFS, Context.MODE_PRIVATE).edit()
      .putStringSet(UNREAD_KEY, marks).apply()
  }

  /** Whether the app lock is on; notifications then stay off the lock screen. */
  val appLock: Boolean get() = settings.get().settings.value.appLock

  /** The process was restarted in the background: the new engine has to bring the hosts up itself. */
  /**
   * Whether the battery hint should offer an exemption. There is no foreground service behind
   * the alerts any more (its ongoing notice was unwanted): every host stays connected while the
   * app is away, but only as long as Android leaves the process alive, and the exemption is
   * what buys that time.
   */
  fun updateBatteryHint() {
    _needsBatteryExemption.value = _hosts.value.isNotEmpty() && !BatteryOptimization.isIgnoring(context)
  }

  /** The process was restarted in the background: the new engine has to bring the hosts up itself. */
  fun connectWatched() {
    _hosts.value.forEach { h -> engineCall("connect ${h.name}") { connect(h.hostId) } }
  }

  private inline fun engineCall(what: String, block: Rexc.() -> Unit) {
    try {
      engine.block()
    } catch (e: RexcException) {
      Timber.w(e, what)
    }
  }

  fun host(hostId: String): Flow<Host?> = hosts.map { list ->
    list.firstOrNull { it.hostId == hostId }
  }.distinctUntilChanged()

  /** Frame and state events for one terminal. */
  fun terminalEvents(terminalId: ULong): Flow<Event> = events.filter {
    (it is Event.Terminal && it.terminalId == terminalId) || (it is Event.TerminalState && it.terminalId == terminalId)
  }

  /** Timeline deltas and state changes for one chat. */
  fun chatEvents(chatId: String): Flow<Event.Chat> =
    events.filterIsInstance<Event.Chat>().filter { it.chatId == chatId }

  /** Timeline deltas and state changes for one pane's conversation, read off the desktop pane. */
  fun paneChatEvents(paneChatId: String): Flow<Event.PaneChat> =
    events.filterIsInstance<Event.PaneChat>().filter { it.paneChatId == paneChatId }

  /** Loads one page of earlier messages; they arrive as a [Event.PaneChat] on [paneChatEvents]. */
  suspend fun loadOlderPage(paneChatId: String): Boolean = call { paneChatMore(paneChatId) }

  /**
   * The pane's conversation once its agent is up, retrying while the command typed into a fresh
   * shell comes up: reading the conversation before it does finds no process to follow.
   */
  suspend fun openPaneChatWhenReady(hostId: String, sessionId: String, blockId: String): PaneChatReady {
    repeat(AGENT_OPEN_TRIES - 1) {
      val ready = openPaneChatOnce(hostId, sessionId, blockId)
      if (ready != PaneChatReady.NOT_AGENT) return ready
      delay(AGENT_OPEN_STEP_MS)
    }
    return openPaneChatOnce(hostId, sessionId, blockId)
  }

  /** One attempt: open, or say why not — a fresh agent with no transcript yet waits instead. */
  private suspend fun openPaneChatOnce(hostId: String, sessionId: String, blockId: String): PaneChatReady = try {
    call { openPaneChat(hostId, sessionId, blockId) }
    PaneChatReady.OPENED
  } catch (_: RexcException.NoTranscript) {
    PaneChatReady.WAITING
  } catch (_: RexcException.NotAnAgent) {
    PaneChatReady.NOT_AGENT
  }

  /** Opens one sub-agent the pane's session spawned as its own read-only conversation. */
  suspend fun openSubagentChat(hostId: String, sessionId: String, blockId: String, agentId: String): String =
    call { openAgentChat(hostId, sessionId, blockId, agentId).paneChatId }

  /** Types a message straight into a pane — Enter included — without a pane chat behind it. */
  suspend fun quickSay(hostId: String, sessionId: String, blockId: String, text: String) =
    call { quickReply(hostId, sessionId, blockId, text, null, true) }

  /**
   * Stops a pane chat and ends the reader block it opened on the server. Fire-and-forget: the
   * screen that owned it is going away, and the close itself is a server round trip.
   */
  fun closePaneChatAsync(paneChatId: String) {
    scope.launch(dispatchers.io) { engineCall("close pane chat $paneChatId") { closePaneChat(paneChatId) } }
  }

  /** A blocking engine call (most are a server round trip), off the main thread. */
  suspend fun <T> call(block: Rexc.() -> T): T = withContext(dispatchers.io) { engine.block() }

  fun connectAll() = engine.connectAll()

  // ---- the app's own tailnet node (see Tailnet.kt) ----
  fun tailnetAvailable(): Boolean = engine.tailnetAvailable()

  fun tailnetStart(dir: String, hostname: String, controlUrl: String) = engine.tailnetStart(dir, hostname, controlUrl)

  fun tailnetStop() {
    engine.tailnetStop()
  }

  fun tailnetLogout() = engine.tailnetLogout()

  fun tailnetStatus(): String = engine.tailnetStatus()

  fun setBackground(background: Boolean) {
    inForeground = !background
    engine.setBackground(background)
  }

  fun terminal(terminalId: ULong): TerminalController = TerminalController(engine, terminalId)

  fun log(message: String, error: Throwable? = null) {
    if (error != null) Timber.w(error, message) else Timber.d(message)
  }
}

/** How long a burst of terminal events settles before the desktop theme is read again. */
private const val DESKTOP_THEME_SETTLE_MS = 400L

/** How long [EngineRepository.openPaneChatWhenReady] keeps asking: the agent's start, 300 ms a try. */
private const val AGENT_OPEN_TRIES = 10
private const val AGENT_OPEN_STEP_MS = 300L

/**
 * Where a pane's conversation stands after [EngineRepository.openPaneChatWhenReady]: open,
 * waiting for its first message (a fresh agent's transcript does not exist yet), or its agent
 * never came up.
 */
enum class PaneChatReady { OPENED, WAITING, NOT_AGENT } private const val DESKTOP_THEME_PREFS = "desktop_theme"
private const val UNREAD_PREFS = "unread_alerts"
private const val UNREAD_KEY = "marks"

/** How one pane's unread mark is keyed: a block id alone repeats across hosts. */
internal fun unreadKey(hostId: String, blockId: String): String = "$hostId/$blockId"
private const val DESKTOP_THEME_BACKGROUND = "background"
private const val DESKTOP_THEME_FOREGROUND = "foreground"
private const val DESKTOP_THEME_PALETTE_SIZE = "palette_size"
private const val DESKTOP_THEME_PALETTE = "palette_"

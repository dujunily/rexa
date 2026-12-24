package dev.namnv.rexc.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.compose.runtime.Immutable
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import timber.log.Timber
import uniffi.rexc_ffi.RexcException

/** What the app's own Tailscale node is doing. */
@Immutable
sealed interface TailnetState {
  /** No node runs. */
  data object Off : TailnetState

  /** Contacting the control server, or waiting for the node to come up. */
  data object Starting : TailnetState

  /** The node needs a sign-in: the browser link that joins this phone to the tailnet. */
  data class NeedsLogin(val url: String) : TailnetState {
    // A registration URL is a bearer secret, even in debug logs.
    override fun toString() = "NeedsLogin"
  }

  /** On the tailnet: the node's name (`rexa-…`) and its tailnet addresses. */
  data class Running(val name: String, val ips: List<String>) : TailnetState

  data class Error(val message: String) : TailnetState
}

/**
 * The app's own Tailscale node, in userspace (libtailscale), the same arrangement Velo uses:
 * the phone needs no Tailscale app and no VPN, and the node carries only this app's dials.
 * The engine does the dialing; this class owns the node's lifecycle and its status for the
 * settings screen, and keeps the sign-in in a directory of its own.
 */
@Singleton
class Tailnet @Inject constructor(
  @ApplicationContext private val context: Context,
  private val repo: EngineRepository,
) {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

  private val _state = MutableStateFlow<TailnetState>(TailnetState.Off)
  val state: StateFlow<TailnetState> = _state.asStateFlow()

  private val _enabled = MutableStateFlow(prefs.getBoolean(ENABLED, false))

  /** The switch's own value: the node is meant to run (whether or not it is up yet). */
  val enabledFlow: StateFlow<Boolean> = _enabled.asStateFlow()

  /** Whether this build carries the node at all (the library ships in the APK). */
  val available: Boolean by lazy {
    // Loading it here puts it in the process under its soname; the engine then dials it by name.
    runCatching { System.loadLibrary("tailscale") }
    repo.tailnetAvailable()
  }

  private var pollJob: Job? = null

  /** When the current node start was asked for: what the up-time and stuck-restart checks read. */
  @Volatile
  private var startedAt: Long = 0L

  init {
    // The engine dials the library by name, so it is loaded before the node's first dial.
    runCatching { System.loadLibrary("tailscale") }
    // A new default network: the node's endpoints moved with it, so the node is restarted.
    NetworkWatcher(context, ::onNetworkChanged).start()
  }

  /** App start: bring the node back up when it was on last run. */
  fun startIfEnabled() {
    if (_enabled.value && available) start()
  }

  /** The settings switch: turning it on starts the node, off stops it (the login stays). */
  fun setEnabled(on: Boolean) {
    _enabled.value = on
    prefs.edit().putBoolean(ENABLED, on).apply()
    if (on) start() else stop()
  }

  fun start() {
    if (!available) {
      publish(TailnetState.Error("This build has no built-in Tailscale."))
      return
    }
    val dir = File(context.filesDir, "tailnet").apply { mkdirs() }
    val hostname = hostname()
    publish(TailnetState.Starting)
    startedAt = System.currentTimeMillis()
    scope.launch {
      try {
        // A restart is how the settings' control server change takes effect too.
        repo.tailnetStop()
        repo.tailnetStart(dir.absolutePath, hostname, prefs.getString(CONTROL_URL, "").orEmpty())
      } catch (e: RexcException) {
        Timber.w(e, "tailnet start")
        // Failing to start is usually the moment of a network switch (the control plane is not
        // reachable yet). One failure used to leave the node down until the next network change,
        // which is what a phone on a flaky link saw as "it never comes back"; retry shortly.
        publish(TailnetState.Error(e.message ?: "The node did not start."))
        delay(START_RETRY_MS)
        if (_enabled.value) start()
        return@launch
      }
      poll()
    }
  }

  fun stop() {
    pollJob?.cancel()
    publish(TailnetState.Off)
    scope.launch { runCatching { repo.tailnetStop() }.onFailure { Timber.w(it, "tailnet stop") } }
  }

  fun logout() {
    scope.launch {
      runCatching { repo.tailnetLogout() }.onFailure { Timber.w(it, "tailnet logout") }
      stop()
      _enabled.value = false
      prefs.edit().putBoolean(ENABLED, false).apply()
    }
  }

  /** Opens the sign-in page for the link the node published. */
  fun openLogin(url: String) {
    runCatching {
      context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }.onFailure { Timber.w(it, "tailnet login link") }
  }

  private fun onNetworkChanged() {
    if (_enabled.value) start()
  }

  /** Reads the node's status until it is stopped; a fresh read answers twice a second at first. */
  private fun poll() {
    pollJob?.cancel()
    pollJob = scope.launch {
      var previous: TailnetState? = null
      var retried = false
      while (true) {
        val next = try {
          readStatus()
        } catch (e: RexcException) {
          Timber.w(e, "tailnet status")
          TailnetState.Error(e.message ?: "The node's status is unreadable.")
        }
        publish(next)
        // The node only now carries traffic: hosts that failed to dial while it was restarting
        // get one reconnect right away instead of waiting out the engine's backoff.
        if (next is TailnetState.Running && previous !is TailnetState.Running) {
          Timber.i("tailnet: up %d ms after start", System.currentTimeMillis() - startedAt)
          repo.tailnetReady()
          retried = false
        }
        // A node that was switched to a network it cannot reach (the control plane is still
        // unreachable right after a change) can sit in Starting indefinitely: its reconnect
        // loops do not give up and nothing tells the app. Past the deadline the node is
        // restarted once, which re-resolves the control server on the new network.
        val stuck = next !is TailnetState.Running && next !is TailnetState.Off && !retried &&
          System.currentTimeMillis() - startedAt > STUCK_RESTART_MS
        if (stuck) {
          Timber.i("tailnet: still not up after %d ms, restarting the node", System.currentTimeMillis() - startedAt)
          retried = true
          start()
          return@launch
        }
        previous = next
        delay(if (next is TailnetState.Running) RUNNING_POLL_MS else STARTING_POLL_MS)
      }
    }
  }

  /** Publishes a change; the log keeps a trace of what the node did without its sign-in link. */
  private fun publish(next: TailnetState) {
    if (_state.value != next) Timber.i("tailnet: %s", next)
    _state.value = next
  }

  private fun readStatus(): TailnetState {
    val text = repo.tailnetStatus()
    val root = if (text.isBlank()) null else runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull()
    val backend = root?.get("BackendState")?.jsonPrimitive?.contentOrNull.orEmpty()
    // Polling runs only while a node was asked for; no readable status yet is a node starting.
    return when {
      root == null || backend.isBlank() -> TailnetState.Starting
      backend == "Running" -> {
        val self = root["Self"]?.jsonObject
        val name = self?.get("DNSName")?.jsonPrimitive?.contentOrNull?.trimEnd('.') ?: hostname()
        val ips = self?.get("TailscaleIPs")?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
        if (_state.value !is TailnetState.Running) logPaths(root)
        TailnetState.Running(name, ips)
      }
      backend == "NeedsLogin" -> {
        val url = root["AuthURL"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (url.isBlank()) TailnetState.Starting else TailnetState.NeedsLogin(url)
      }
      backend == "NeedsMachineAuth" -> TailnetState.Error("Waiting for the tailnet to approve this device.")
      backend == "Stopped" || backend == "NoState" -> TailnetState.Off
      else -> TailnetState.Starting
    }
  }

  /** The node's tailnet name: stable per phone, lowercase, letters digits and dashes only. */
  private fun hostname(): String =
    "rexa-" + Build.MODEL.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(HOSTNAME_MAX).ifBlank { "phone" }

  /**
   * One line per peer: the direct address when the path is direct, the DERP region when it is
   * relayed. A relayed path is what makes a cellular session open slowly, so the log says
   * which one the node got without anyone reading the full status.
   */
  private fun logPaths(root: JsonObject) {
    val peers = root["Peer"]?.jsonObject ?: return
    val paths = peers.values.mapNotNull { entry ->
      val peer = entry.jsonObject
      val name = peer["HostName"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
      val direct = peer["CurAddr"]?.jsonPrimitive?.contentOrNull.orEmpty()
      val relay = peer["Relay"]?.jsonPrimitive?.contentOrNull.orEmpty()
      "$name=${if (direct.isNotEmpty()) "direct $direct" else "relay ${relay.ifEmpty { "?" }}"}"
    }
    Timber.i("tailnet: paths %s", paths.joinToString())
  }

  private companion object {
    const val PREFS = "tailnet"
    const val ENABLED = "enabled"
    const val CONTROL_URL = "control_url"
    const val STARTING_POLL_MS = 500L
    const val RUNNING_POLL_MS = 5_000L

    /** A node that fails to start is retried this soon (a network switch is usually the cause). */
    const val START_RETRY_MS = 3_000L

    /** A node not up this long after its start is restarted once; see poll(). */
    const val STUCK_RESTART_MS = 25_000L
    const val HOSTNAME_MAX = 32
  }
}

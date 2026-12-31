package ai.openclaw.wear

import ai.openclaw.app.LocationMode
import ai.openclaw.app.gateway.DeviceAuthStore
import ai.openclaw.app.gateway.DeviceIdentityStore
import ai.openclaw.app.gateway.GatewayBootstrapHandoff
import ai.openclaw.app.gateway.GatewayClientInfo
import ai.openclaw.app.gateway.GatewayConnectOptions
import ai.openclaw.app.gateway.GatewayEndpoint
import ai.openclaw.app.gateway.GatewayHelloSummary
import ai.openclaw.app.gateway.GatewayNodeInvokeRequest
import ai.openclaw.app.gateway.GatewayOperatorScopePolicy
import ai.openclaw.app.gateway.GatewayRegistryEntry
import ai.openclaw.app.gateway.GatewayRequestDefinitiveFailure
import ai.openclaw.app.gateway.GatewayRequestNotEnqueued
import ai.openclaw.app.gateway.GatewayRequestRejected
import ai.openclaw.app.gateway.GatewaySession
import ai.openclaw.app.gateway.GatewayTlsParams
import ai.openclaw.app.gateway.GatewayTlsProbeRunner
import ai.openclaw.app.gateway.GatewayTlsTrustDecision
import ai.openclaw.app.gateway.decideGatewayTlsTrust
import ai.openclaw.app.gateway.isGatewayTlsSystemTrustCandidate
import ai.openclaw.app.gateway.probeGatewayTlsFingerprint
import ai.openclaw.app.hasPermission
import ai.openclaw.app.node.LocationCaptureManager
import ai.openclaw.app.node.LocationHandler
import ai.openclaw.wear.shared.WearRealtimeTalkSnapshot
import ai.openclaw.wear.shared.WearReplyText
import ai.openclaw.wear.shared.WearReplyTextPage
import ai.openclaw.wear.shared.WearReplyTextStatus
import ai.openclaw.wear.shared.projectWearFullReply
import ai.openclaw.wear.shared.wearReplyEntryId
import ai.openclaw.wear.shared.wearReplyIsSynthetic
import ai.openclaw.wear.shared.wearReplyIsTruncated
import ai.openclaw.wear.shared.wearReplyText
import android.Manifest
import android.content.Context
import android.content.pm.ApplicationInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.util.UUID

// A real watch coming back from the system voice screen reconnects through the public endpoint; that takes
// longer than a few seconds, so keep retrying for 30 s before parking the message for a manual Retry.
private const val LEASE_WAIT_ATTEMPTS = 60
private const val LEASE_WAIT_STEP_MS = 500L
private const val MAX_SEND_CHARS = 4000
private const val OUTBOX_RETRY_MS = 3_000L
private const val LATE_DELIVERY_MS = 20_000L
private const val WEAR_MAX_RECONNECT_DELAY_MS = 8_000L // the watch connects only while in use, so never wait 30–60 s

internal val wearOperatorScopePolicy =
  GatewayOperatorScopePolicy(
    requestedScopes = setOf("operator.read", "operator.write", "operator.approvals"),
    rejectedGrantScopes = setOf("operator.admin", "operator.pairing"),
  )

internal data class WearDirectSend(
  val sessionKey: String,
  val message: String,
  val agentId: String?,
  val key: String = "wear-${UUID.randomUUID()}",
)

internal data class WearDirectSession(
  val key: String,
  val title: String,
  val agentId: String?,
)

internal data class WearDirectReply(
  val message: WearChatMessage,
  val readPage: suspend (Int, String?) -> WearReplyTextPage,
)

internal data class WearTrustPrompt(
  val generation: Long,
  val fingerprint: String,
  val previous: String?,
)

internal data class WearInputOwner(
  val revision: Long,
  val gatewayId: String?,
  val sessionKey: String?,
)

internal class WearApprovalAttempt(
  val id: String,
) {
  // Runtime-lock owned: a queued frame, not a started coroutine, makes the outcome uncertain.
  var submitted = false
}

internal data class WearDirectState(
  val selected: GatewayRegistryEntry? = null,
  val gateways: List<GatewayRegistryEntry> = emptyList(),
  val connected: Boolean = false,
  val busy: Boolean = false,
  val connectionManagementRequired: Boolean = false,
  val status: String = "Disconnected",
  val error: String? = null,
  val trust: WearTrustPrompt? = null,
  val sessionKey: String? = null,
  val sessionAgentId: String? = null,
  val sessions: List<WearDirectSession> = emptyList(),
  val messages: List<WearChatMessage> = emptyList(),
  val streamText: String? = null,
  val runId: String? = null,
  val pendingSend: WearDirectSend? = null,
  val sending: Boolean = false,
  val sendUnknown: Boolean = false,
  /** Key of the user's latest message once its run ended without an answer, as Claw does with background talk. */
  val unansweredSend: String? = null,
  val approvals: List<WearApproval> = emptyList(),
  val approvalsReady: Boolean = false,
  val approvalsIncomplete: Boolean = false,
  val resolving: Map<String, WearApprovalAttempt> = emptyMap(),
  val locationMode: LocationMode = LocationMode.Off,
  /** True while the watch's node session is connected and can answer location.get. */
  val locationShared: Boolean = false,
  val talk: WearRealtimeTalkSnapshot = WearRealtimeTalkSnapshot(),
  val talkBusy: Boolean = false,
  val talkCapturing: Boolean = false,
  val talkPlaying: Boolean = false,
)

internal enum class WearVoiceDelivery { Delivered, Waiting, Held }

/** One foreground connection intent owns all direct transport, storage and conversation effects. */
internal class WearDirectRuntime(
  private val context: Context,
  private val scope: CoroutineScope,
  private val store: WearGatewayStore = WearGatewayStore.create(context),
  private val outbox: WearVoiceOutbox = WearVoiceOutbox(File(context.filesDir, WearVoiceOutbox.FILE_NAME)),
) {
  private val identity = DeviceIdentityStore.withPrefs(context, store)
  private val spokenLog: WearSpokenLog? get() = (context.applicationContext as? WearApplication)?.spokenLog
  private val tokens = DeviceAuthStore(store)
  private val lock = Any()
  private val cleanup = Mutex()
  private val tlsProbe = GatewayTlsProbeRunner(scope, ::probeGatewayTlsFingerprint)
  private var generation = 0L
  private var phoneProxyRevision = 0L
  private var selectionRevision = 0L
  private var visible = false
  private var stopped = false
  private var owner: Owner? = null
  private var nodeOwner: NodeOwner? = null
  private var feed = WearApprovalFeed()
  private var conversation = 0L
  private var lastSendKey: String? = null
  private var historyRevision = 0L
  private var chatRevision = 0L
  private var transcriptRevision = 0L
  private val mutableState =
    MutableStateFlow(
      WearDirectState(selected = store.registry.activeEntry(), gateways = store.registry.entries.value, locationMode = store.locationMode.value),
    )
  val state = mutableState.asStateFlow()
  val queuedMessages = outbox.entries

  private data class Owner(
    val generation: Long,
    val endpoint: GatewayEndpoint,
    val session: GatewaySession,
    val handoff: GatewayBootstrapHandoff?,
    val fingerprint: String?,
  )

  /** Separate node-role socket; the operator session never advertises device commands. */
  private data class NodeOwner(
    val generation: Long,
    val session: GatewaySession,
  )

  private val locationHandler =
    LocationHandler(
      appContext = context,
      location = LocationCaptureManager(context),
      isForeground = { synchronized(lock) { visible } },
      locationMode = { store.locationMode.value },
      backgroundLocationEnabled = { false },
      locationPreciseEnabled = { true },
    )

  private val trackCommands by lazy {
    val app = context.applicationContext as WearApplication
    // Stricter than [visible], which outlives the screen by a grace period in which no service may start.
    WearTrackCommands(app.trackRecorder, isForeground = app::isActivityVisible)
  }

  /** Watch-owned realtime Talk on the direct operator session; it never routes through the phone. */
  val talk =
    WearDirectTalkClient(
      context = context,
      scope = scope,
      isConnected = { state.value.connected },
      requestGateway = ::talkRequest,
      sendGatewayFrame = ::talkFrame,
      onSnapshot = { snapshot ->
        val wasActive =
          synchronized(lock) {
            mutableState.value.talk.active
              .also { mutableState.value = mutableState.value.copy(talk = snapshot) }
          }
        if (snapshot.active && !wasActive) WearTalkForegroundService.start(context)
        if (!snapshot.active && wasActive) WearTalkForegroundService.stop(context)
      },
      onAudioState = { capturing, playing ->
        synchronized(lock) { mutableState.value = mutableState.value.copy(talkCapturing = capturing, talkPlaying = playing) }
      },
    )

  private val connectivity = context.getSystemService(ConnectivityManager::class.java)
  private val diagnosticsEnabled = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
  private val diagFile = (context.applicationContext as? WearApplication)?.diagFile

  /** Debug builds only: connection lifecycle with reasons, to tell network loss from Gateway closes. */
  private fun connectionLog(message: String) {
    if (!diagnosticsEnabled) return
    Log.i("WearConnDiag", message)
    diagFile?.append(message)
  }

  private val networkCallback =
    object : ConnectivityManager.NetworkCallback() {
      override fun onAvailable(network: Network) {
        connectionLog("network available $network")
        val current = synchronized(lock) { owner.takeIf { visible && !stopped } } ?: return
        // Registering the callback reports the current network as available. Closing the attempt already opening on
        // it cost a reconnect each time the watch was raised (Gateway "closed before connect" 20 ms in, 2026-12-01).
        if (network == socketNetwork) current.session.skipReconnectBackoff() else current.session.retryAfterNetworkRestore()
      }

      override fun onLost(network: Network) = connectionLog("network lost $network")

      // Android cuts this app's network ~6 s after the screen turns off (2026-12-14); the retry loop then backs off on
      // DNS failures. Unblocked (screen back on) is the moment a retry can succeed, so skip the remaining wait.
      override fun onBlockedStatusChanged(
        network: Network,
        blocked: Boolean,
      ) {
        connectionLog("network $network blocked for this app=$blocked")
        if (blocked) return
        val (session, nodeSession) = synchronized(lock) { owner?.session.takeIf { visible && !stopped } to nodeOwner?.session }
        session?.skipReconnectBackoff()
        nodeSession?.skipReconnectBackoff()
      }

      override fun onCapabilitiesChanged(
        network: Network,
        capabilities: NetworkCapabilities,
      ) {
        val transport =
          when {
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) -> "bluetooth"
            else -> "other"
          }
        val validated = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        val key = "$network:$transport:$validated"
        // LTE data coming back on the same network brings no onAvailable, so the loop would wait out its backoff.
        if (validated && lastNetworkKey == "$network:$transport:false") {
          connectionLog("network $network has internet again: skipping backoff")
          val (session, nodeSession) = synchronized(lock) { owner?.session.takeIf { visible && !stopped } to nodeOwner?.session }
          session?.skipReconnectBackoff()
          nodeSession?.skipReconnectBackoff()
        }
        if (key != lastNetworkKey) {
          lastNetworkKey = key
          connectionLog("default network $network transport=$transport validated=$validated")
        }
        if (validated) moveToDefaultNetwork(network)
      }
    }

  private val screenReceiver =
    object : android.content.BroadcastReceiver() {
      override fun onReceive(
        context: Context,
        intent: android.content.Intent,
      ) {
        connectionLog(if (intent.action == android.content.Intent.ACTION_SCREEN_ON) "screen on" else "screen off")
      }
    }

  init {
    if (diagnosticsEnabled) {
      val filter =
        android.content.IntentFilter().apply {
          addAction(android.content.Intent.ACTION_SCREEN_ON)
          addAction(android.content.Intent.ACTION_SCREEN_OFF)
        }
      runCatching { context.applicationContext.registerReceiver(screenReceiver, filter) }
    }
  }

  // A socket stays on the network it was opened on. Wear wakes on LTE and brings Wi-Fi back seconds later, then
  // tears LTE data down ~30 s after that ("Software caused connection abort"), which kills Talk mid-session; so
  // when a different validated network becomes the default, move the connection onto it right away.
  @Volatile private var socketNetwork: Network? = null

  private fun moveToDefaultNetwork(network: Network) {
    val previous = socketNetwork
    socketNetwork = network
    if (previous == null || previous == network) return
    val (session, nodeSession) = synchronized(lock) { owner?.session.takeIf { visible && !stopped } to nodeOwner?.session }
    if (session == null) return
    connectionLog("default network changed $previous -> $network: reconnecting")
    session.reconnect()
    nodeSession?.reconnect()
  }

  @Volatile private var lastNetworkKey: String? = null

  /** Debug builds: incoming Gateway events per second, to see whether the receive path is flowing or stuck. */
  private val eventCounter =
    object {
      private var windowStart = android.os.SystemClock.elapsedRealtime()
      private val counts = mutableMapOf<String, Int>()
      private var bytes = 0L

      @Synchronized
      fun record(
        event: String,
        size: Int,
      ) {
        if (!diagnosticsEnabled) return
        counts.merge(event, 1, Int::plus)
        bytes += size
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - windowStart >= 1_000) {
          connectionLog("events $counts bytes=$bytes")
          windowStart = now
          counts.clear()
          bytes = 0
        }
      }
    }

  fun isPhoneProxySelected(): Boolean =
    synchronized(lock) {
      val state = mutableState.value
      state.selected == null && !state.busy && !state.connectionManagementRequired
    }

  fun capturePhoneProxy(): WearProxyEnqueueGuard {
    val selected =
      synchronized(lock) {
        if (!isPhoneProxySelected()) throw WearProxyException("phone_changed", "Phone Proxy is not selected")
        phoneProxyRevision
      }
    return { enqueue ->
      synchronized(lock) {
        // Pending phone acknowledgments survive direct visibility and failed setup attempts.
        // Only a committed departure from Phone Proxy retires this route, including a round trip.
        if (phoneProxyRevision != selected || store.registry.activeStableId.value != null) throw WearProxyException("phone_changed", "Watch connection changed")
        enqueue()
      }
    }
  }

  fun inputOwner(): WearInputOwner =
    synchronized(lock) {
      WearInputOwner(selectionRevision, mutableState.value.selected?.stableId, mutableState.value.sessionKey)
    }

  private fun invalidateInput() {
    synchronized(lock) { selectionRevision += 1 }
  }

  fun setVisible(value: Boolean) {
    val changed =
      synchronized(lock) {
        (visible != value).also { visible = value }
      }
    if (!changed) {
      if (value) wakeConnection()
      return
    }
    connectionLog("visible=$value")
    if (value) {
      connectivity.registerDefaultNetworkCallback(networkCallback)
      if (!stopped && state.value.selected != null) reconnect()
    } else {
      runCatching { connectivity.unregisterNetworkCallback(networkCallback) }
      scheduleOutboxDelivery()
      // Phone Proxy keeps receiving replies in the background; only direct work retires here.
      if (!isPhoneProxySelected()) changeIntent { publish(it) { copy(status = "Paused") } }
    }
  }

  fun setup(raw: String) {
    synchronized(lock) {
      mutableState.value = mutableState.value.copy(connectionManagementRequired = true, error = null)
    }
    val setup =
      try {
        parseWearGatewaySetup(raw)
      } catch (error: IllegalArgumentException) {
        synchronized(lock) { mutableState.value = mutableState.value.copy(error = error.message) }
        return
      }
    invalidateInput()
    stopped = false
    changeIntent { intent ->
      val deviceId = identity.loadOrCreate().deviceId
      synchronized(lock) {
        if (generation != intent) return@changeIntent
        store.replace(setup, deviceId)
        phoneProxyRevision += 1
      }
      publishRegistry(intent, clearConversation = true)
      connect(intent, setup.endpoint)
    }
  }

  fun cancelSetup() {
    invalidateInput()
    changeIntent { intent ->
      publishRegistry(intent, clearConversation = false)
      publish(intent) { copy(connectionManagementRequired = false, error = null) }
      store.registry.activeEntry()?.let { connect(intent, it.endpoint()) }
    }
  }

  fun selectGateway(stableId: String) {
    invalidateInput()
    stopped = false
    changeIntent { intent ->
      synchronized(lock) {
        if (generation != intent) return@changeIntent
        check(store.registry.setActiveSynchronously(stableId)) { "Could not save the selected Gateway." }
        phoneProxyRevision += 1
      }
      publishRegistry(intent, clearConversation = true)
      store.registry.activeEntry()?.let { connect(intent, it.endpoint()) }
    }
  }

  fun selectPhoneProxy() {
    invalidateInput()
    changeIntent { intent ->
      synchronized(lock) {
        if (generation != intent) return@changeIntent
        check(store.registry.setActiveSynchronously(null)) { "Could not save Phone Proxy selection." }
      }
      publishRegistry(intent, clearConversation = true)
    }
  }

  fun forget(stableId: String) {
    val id = stableId.trim()
    scope.launch {
      cleanup.withLock {
        // Classify under the same lock that admits retirement; an inactive removal
        // must not retire another gateway's transport, input or conversation.
        changeIntent(admit = {
          if (store.registry.activeStableId.value == id) {
            selectionRevision += 1
            true
          } else {
            try {
              store.forget(id, identity.loadOrCreate().deviceId)
              outbox.removeGateway(id)
              mutableState.value = mutableState.value.copy(gateways = store.registry.entries.value)
            } catch (error: CancellationException) {
              throw error
            } catch (_: Exception) {
              mutableState.value = mutableState.value.copy(error = "Could not remove the saved Gateway. Try Forget again.")
            }
            false
          }
        }) { intent ->
          val deviceId = identity.loadOrCreate().deviceId
          synchronized(lock) {
            if (generation != intent) return@changeIntent
            store.forget(id, deviceId)
            outbox.removeGateway(id)
          }
          publishRegistry(intent, clearConversation = true)
        }
      }
    }
  }

  fun disconnect() {
    invalidateInput()
    stopped = true
    changeIntent { publish(it) { copy(status = "Disconnected") } }
  }

  /**
   * The user just opened or long-pressed into the app. The runtime may still count as visible (the hide grace outlives a
   * screen-off) while its socket died with the background network and the loop sits in a multi-second backoff; skip
   * that wait so Talk does not start late.
   */
  fun wakeConnection() {
    if (stopped || state.value.connected) return
    val session = synchronized(lock) { owner?.session } ?: return
    connectionLog("woken while disconnected: skipping backoff")
    // Unlike reconnect(), this leaves a handshake that is already under way alone.
    session.skipReconnectBackoff()
  }

  fun reconnect() {
    stopped = false
    changeIntent { intent ->
      store.registry.activeEntry()?.let { connect(intent, it.endpoint()) }
    }
  }

  private fun changeIntent(
    admit: () -> Boolean = { true },
    action: suspend (Long) -> Unit,
  ) {
    val (intent, retired, retiredNode) =
      synchronized(lock) {
        if (!admit()) return
        generation += 1
        conversation += 1
        val retired = owner
        val retiredNode = nodeOwner
        retired?.handoff?.invalidate()
        owner = null
        nodeOwner = null
        feed = WearApprovalFeed()
        mutableState.value =
          mutableState.value.copy(
            connected = false,
            busy = true,
            trust = null,
            error = null,
            approvalsReady = false,
            sending = false,
            sendUnknown = mutableState.value.sendUnknown || mutableState.value.sending,
          )
        Triple(generation, retired, retiredNode)
      }
    // Never take a GatewaySession lock while holding the runtime lock: callbacks use the reverse order.
    retired?.session?.disconnect()
    retiredNode?.session?.disconnect()
    talk.disconnectLocal()
    tlsProbe.cancel()
    scope.launch {
      cleanup.withLock {
        retired?.session?.disconnectAndJoin()
        retiredNode?.session?.disconnectAndJoin()
        tlsProbe.cancelAndJoin()
        if (!current(intent)) return@withLock
        try {
          action(intent)
        } catch (error: CancellationException) {
          throw error
        } catch (_: Exception) {
          // A failed route change must retain recovery UI even when Phone Proxy was selected.
          publish(intent) { copy(connectionManagementRequired = true, error = "Could not update the watch connection. Retry or enter a new limited setup code.") }
        } finally {
          publish(intent) { copy(busy = false) }
        }
      }
    }
  }

  private fun publishRegistry(
    intent: Long,
    clearConversation: Boolean,
  ) = publish(intent) {
    val next = if (clearConversation) WearDirectState(locationMode = store.locationMode.value) else this
    next.copy(selected = store.registry.activeEntry(), gateways = store.registry.entries.value)
  }

  private fun caTrustedKey(endpoint: GatewayEndpoint) = "gateway.tls.ca-trusted.${endpoint.stableId}"

  private suspend fun connect(
    intent: Long,
    endpoint: GatewayEndpoint,
    acceptedFingerprint: String? = null,
  ) {
    if (!current(intent) || !visible || stopped) return
    connectionLog("connect ${endpoint.host}:${endpoint.port}")
    socketNetwork = connectivity.activeNetwork
    publish(intent) { copy(status = "Connecting") }
    var fingerprint = acceptedFingerprint
    // Once a public-DNS endpoint has validated against the system CA store, the session's own TLS check (platform CA +
    // hostname) is the whole decision; the probe only adds a DNS round trip that can hang on a dying network.
    val caTrusted = isGatewayTlsSystemTrustCandidate(endpoint.host) && store.getString(caTrustedKey(endpoint)) != null
    if (endpoint.tlsEnabled && fingerprint == null && !caTrusted) {
      val probe = tlsProbe.probe(endpoint.host, endpoint.port)
      if (!current(intent)) return
      probe.failure?.let { connectionLog("tls probe failed: $it") }
      when (val trust = decideGatewayTlsTrust(store.getString("gateway.tls.${endpoint.stableId}"), isGatewayTlsSystemTrustCandidate(endpoint.host), probe)) {
        GatewayTlsTrustDecision.SystemTrusted -> {
          if (store.getString(caTrustedKey(endpoint)) == null) store.putStringSynchronously(caTrustedKey(endpoint), "1")
        }

        is GatewayTlsTrustDecision.PinnedTrust -> {
          fingerprint = trust.fingerprintSha256
        }

        is GatewayTlsTrustDecision.PromptRequired -> {
          // A gateway that has validated against the system CA store never legitimately needs a manual pin; a prompt
          // here means something on the path is presenting another certificate, and one tap would pin it for good.
          if (trust.previousFingerprintSha256 == null && store.getString(caTrustedKey(endpoint)) != null) {
            publish(intent) { copy(error = "Gateway certificate is not trusted on this network. Try another network.") }
            return
          }
          publish(intent) {
            copy(
              status = "Verify Gateway certificate",
              trust = trust.fingerprintSha256?.let { WearTrustPrompt(intent, it, trust.previousFingerprintSha256) },
              error = if (trust.fingerprintSha256 == null) "No certificate was received. Check the Gateway TLS endpoint." else null,
            )
          }
          return
        }

        is GatewayTlsTrustDecision.Failed -> {
          publish(intent) { copy(error = "Gateway TLS is unavailable. Check the endpoint and retry.") }
          return
        }
      }
    }
    val bootstrap = store.bootstrap(endpoint.stableId)
    val handoff = bootstrap?.let { store.handoff(endpoint.stableId, it) }
    val role = if (bootstrap == null) "operator" else "node"
    val session =
      GatewaySession(
        scope = scope,
        identityStore = identity,
        deviceAuthStore = tokens,
        maxReconnectDelayMs = WEAR_MAX_RECONNECT_DELAY_MS,
        onConnected = { hello ->
          connectionLog("connected")
          connected(intent, endpoint, hello)
        },
        onDisconnected = { message ->
          connectionLog("disconnected: $message")
          socketNetwork = connectivity.activeNetwork // the retry opens its socket on the current default
          // The closed physical lease cannot commit its send failure, so settle the visible attempt here.
          publish(intent) {
            copy(
              connected = false,
              approvalsReady = false,
              status = "Disconnected",
              sending = false,
              sendUnknown = sendUnknown || sending,
            )
          }
        },
        onConnectFailure = { error, _ ->
          connectionLog("connect failed: code=${error.details?.code} ${error.message}")
          publish(intent) {
            copy(
              error =
                if (error.details?.code == "CLIENT_SCOPE_POLICY") {
                  "Full-access credentials are not accepted. Enter a new limited setup code."
                } else {
                  "Gateway connection failed. Check connectivity or enter a new limited setup code."
                },
            )
          }
        },
        onEvent = { event, payload -> receive(intent, event, payload) },
      )
    val accepted =
      synchronized(lock) {
        if (generation != intent) {
          false
        } else {
          owner = Owner(intent, endpoint, session, handoff, fingerprint)
          true
        }
      }
    if (!accepted) return
    session.connect(
      endpoint,
      token = null,
      bootstrapToken = bootstrap,
      password = null,
      options =
        GatewayConnectOptions(
          role = role,
          scopes = if (role == "operator") wearOperatorScopePolicy.requestedScopes.toList() else emptyList(),
          caps = if (role == "operator") listOf("session-scoped-events", "approvals") else emptyList(),
          commands = emptyList(),
          permissions = emptyMap(),
          client =
            GatewayClientInfo(
              "openclaw-android",
              "OpenClaw Watch",
              "1",
              "android ${Build.VERSION.RELEASE}",
              if (role == "node") "node" else "ui",
              identity.loadOrCreate().deviceId,
              "android",
              Build.MODEL,
            ),
          operatorScopePolicy = wearOperatorScopePolicy,
        ),
      tls = if (endpoint.tlsEnabled) GatewayTlsParams(fingerprint) else null,
      bootstrapHandoff = handoff,
    )
    if (!current(intent)) session.disconnect()
  }

  fun acceptCertificate(prompt: WearTrustPrompt) {
    scope.launch {
      cleanup.withLock {
        // Intent retirement does not take cleanup; pin admission and commit share its runtime lock.
        val endpoint =
          synchronized(lock) {
            if (generation != prompt.generation || mutableState.value.trust != prompt) return@withLock
            val selected = mutableState.value.selected?.endpoint() ?: return@withLock
            if (!store.putStringSynchronously("gateway.tls.${selected.stableId}", prompt.fingerprint)) {
              mutableState.value = mutableState.value.copy(error = "Could not save certificate trust.")
              return@withLock
            }
            mutableState.value = mutableState.value.copy(trust = null)
            selected
          }
        connect(prompt.generation, endpoint, prompt.fingerprint)
      }
    }
  }

  private fun connected(
    intent: Long,
    endpoint: GatewayEndpoint,
    hello: GatewayHelloSummary,
  ) {
    if (!current(intent)) return
    if (hello.authRole == "node") {
      scope.launch {
        cleanup.withLock {
          val bootstrapOwner = synchronized(lock) { owner?.takeIf { it.generation == intent } } ?: return@withLock
          bootstrapOwner.session.disconnectAndJoin()
          if (!current(intent)) return@withLock
          if (bootstrapOwner.handoff?.completed != true || store.bootstrap(endpoint.stableId) != null) {
            publish(intent) { copy(error = "Pairing was not saved. Enter a new limited setup code.") }
          } else {
            connect(intent, endpoint)
          }
        }
      }
      return
    }
    publish(intent) {
      copy(connected = true, status = "Connected directly", error = null, sessionKey = sessionKey ?: hello.mainSessionKey)
    }
    startNodeSession(intent)
    refresh()
    pumpOutbox()
  }

  /** Location is watch-owned: it never follows the phone's selector and stops with the direct session. */
  fun setLocationMode(mode: LocationMode) {
    store.setLocationMode(mode)
    val (intent, retired) =
      synchronized(lock) {
        val retired = if (mode == LocationMode.Off) nodeOwner.also { nodeOwner = null } else null
        generation to retired
      }
    publish(intent) { copy(locationMode = mode, locationShared = locationShared && retired == null) }
    retired?.session?.disconnect()
    if (mode != LocationMode.Off && state.value.connected) startNodeSession(intent)
  }

  private fun hasLocationPermission(): Boolean = context.hasPermission(Manifest.permission.ACCESS_FINE_LOCATION) || context.hasPermission(Manifest.permission.ACCESS_COARSE_LOCATION)

  /** Opens the node-role socket that answers location.get and location.track.*; it reuses the operator session's endpoint and trust. */
  private fun startNodeSession(intent: Long) {
    if (store.locationMode.value == LocationMode.Off) return
    val (endpoint, fingerprint) =
      synchronized(lock) {
        if (generation != intent || !visible || stopped || nodeOwner != null) return
        val current = owner ?: return
        current.endpoint to current.fingerprint
      }
    val session =
      GatewaySession(
        scope = scope,
        identityStore = identity,
        deviceAuthStore = tokens,
        maxReconnectDelayMs = WEAR_MAX_RECONNECT_DELAY_MS,
        onConnected = { publish(intent) { copy(locationShared = true) } },
        onDisconnected = { publish(intent) { copy(locationShared = false) } },
        onEvent = { _, _ -> },
        onInvoke = ::handleNodeInvoke,
      )
    val accepted =
      synchronized(lock) {
        if (generation != intent || nodeOwner != null) {
          false
        } else {
          nodeOwner = NodeOwner(intent, session)
          true
        }
      }
    if (!accepted) return
    session.connect(
      endpoint,
      token = null,
      bootstrapToken = null,
      password = null,
      options =
        GatewayConnectOptions(
          role = "node",
          scopes = emptyList(),
          caps = listOf("location"),
          commands = listOf("location.get") + WearTrackCommands.ALL,
          permissions = mapOf("location" to hasLocationPermission()),
          client =
            GatewayClientInfo(
              "openclaw-android",
              "OpenClaw Watch",
              "1",
              "android ${Build.VERSION.RELEASE}",
              "node",
              identity.loadOrCreate().deviceId,
              "android",
              Build.MODEL,
            ),
        ),
      tls = if (endpoint.tlsEnabled) GatewayTlsParams(fingerprint) else null,
      bootstrapHandoff = null,
    )
    if (!current(intent)) session.disconnect()
  }

  private suspend fun handleNodeInvoke(request: GatewayNodeInvokeRequest): GatewaySession.InvokeResult =
    when (request.command) {
      "location.get" -> locationHandler.handleLocationGet(request.paramsJson)
      else -> trackCommands.handle(request.command, request.paramsJson)
    }

  fun selectSession(
    key: String,
    agentId: String? = null,
  ) {
    synchronized(lock) {
      if (mutableState.value.sessionKey == key && (agentId == null || mutableState.value.sessionAgentId == agentId)) return
      invalidateInput()
      conversation += 1
      feed = WearApprovalFeed()
      mutableState.value =
        mutableState.value.copy(
          sessionKey = key,
          sessionAgentId = agentId,
          messages = emptyList(),
          approvals = emptyList(),
          approvalsReady = false,
          streamText = null,
          runId = null,
          pendingSend = null,
          sending = false,
          sendUnknown = false,
          resolving = emptyMap(),
        )
    }
    // Replacing the socket drops all old session subscriptions and their late events.
    reconnect()
  }

  private data class RequestContext(
    val intent: Long,
    val conversation: Long,
    val lease: GatewaySession.RequestLease,
    val replay: Long? = null,
    val approval: WearApprovalAttempt? = null,
  )

  private fun capture(): RequestContext? {
    val snapshot = synchronized(lock) { owner?.let { Triple(it, generation, conversation) } } ?: return null
    val lease = snapshot.first.session.captureRequestLease() ?: return null
    return RequestContext(snapshot.second, snapshot.third, lease).takeIf { requestCurrent(it) }
  }

  private fun requestCurrent(request: RequestContext): Boolean =
    synchronized(lock) {
      generation == request.intent && conversation == request.conversation && visible && !stopped &&
        (request.replay == null || feed.isCurrent(request.replay)) &&
        (request.approval == null || mutableState.value.resolving[request.approval.id] === request.approval)
    }

  private suspend fun request(
    request: RequestContext,
    method: String,
    params: JsonObject,
    onEnqueued: (() -> Unit)? = null,
  ): JsonObject {
    val raw =
      request.lease.request(method, params.toString(), withEnqueue = { enqueue ->
        synchronized(lock) {
          if (!requestCurrent(request)) throw GatewayRequestNotEnqueued("Watch route changed")
          enqueue()
          onEnqueued?.invoke()
        }
      })
    return Json.parseToJsonElement(raw) as? JsonObject ?: error("Invalid Gateway result")
  }

  /**
   * True when the Gateway answers a tiny request quickly. A socket left open while the app was in the background can
   * be silently dead (Android cuts background network); then this forces a reconnect and returns false, and the caller
   * retries once the fresh connection reports connected.
   */
  suspend fun probeConnection(): Boolean =
    try {
      talkRequest("health", "{}", LIVENESS_TIMEOUT_MS)
      true
    } catch (err: CancellationException) {
      throw err
    } catch (_: GatewayRequestRejected) {
      true // the Gateway answered (e.g. scope denied), so the connection is alive
    } catch (err: Throwable) {
      if (err is GatewayRequestNotEnqueued && !state.value.connected) {
        // Nothing to probe. A forced reconnect would throw away the handshake under way, slow on LTE.
        wakeConnection()
        return false
      }
      connectionLog("liveness probe failed: reconnecting")
      val session = synchronized(lock) { owner?.session }
      session?.reconnect()
      false
    }

  fun startTalk() {
    val sessionKey = state.value.sessionKey ?: return
    if (!state.value.connected || state.value.talkBusy) return
    setTalkBusy(true)
    scope.launch {
      try {
        talk.start(sessionKey)
      } finally {
        setTalkBusy(false)
      }
    }
  }

  fun stopTalk() {
    setTalkBusy(true)
    scope.launch {
      try {
        talk.stop()
      } finally {
        setTalkBusy(false)
      }
    }
  }

  private fun setTalkBusy(value: Boolean) = synchronized(lock) { mutableState.value = mutableState.value.copy(talkBusy = value) }

  private suspend fun talkRequest(
    method: String,
    paramsJson: String?,
    timeoutMs: Long,
  ): String {
    val request = capture() ?: throw GatewayRequestNotEnqueued("Watch is not connected")
    val started = android.os.SystemClock.elapsedRealtime()
    connectionLog("req $method")
    return try {
      request.lease
        .request(method, paramsJson, timeoutMs) { enqueue ->
          synchronized(lock) {
            if (!requestCurrent(request)) throw GatewayRequestNotEnqueued("Watch route changed")
            enqueue()
          }
        }.also { connectionLog("res $method ${android.os.SystemClock.elapsedRealtime() - started}ms") }
    } catch (err: Throwable) {
      connectionLog("err $method ${android.os.SystemClock.elapsedRealtime() - started}ms ${err::class.java.simpleName}: ${err.message}")
      throw err
    }
  }

  private suspend fun talkFrame(
    method: String,
    paramsJson: String?,
    timeoutMs: Long,
    onError: (String) -> Unit,
  ) {
    val request = capture() ?: throw GatewayRequestNotEnqueued("Watch is not connected")
    val session =
      synchronized(lock) { owner?.takeIf { it.generation == request.intent }?.session }
        ?: throw GatewayRequestNotEnqueued("Watch is not connected")
    session.sendRequestFrameForEndpoint(
      request.lease.endpointStableId,
      method,
      paramsJson,
      timeoutMs,
      withEnqueue = { enqueue ->
        synchronized(lock) {
          if (!requestCurrent(request)) throw GatewayRequestNotEnqueued("Watch route changed")
          enqueue()
        }
      },
      onError = { error -> onError(error.message) },
    )
  }

  private fun commit(
    request: RequestContext,
    action: () -> Unit,
  ): Boolean {
    var committed = false
    request.lease.commitIfCurrent {
      synchronized(lock) {
        if (requestCurrent(request)) {
          action()
          committed = true
        }
      }
    }
    return committed
  }

  fun refresh() {
    val captured = capture() ?: return
    var admitted: RequestContext? = null
    commit(captured) {
      // The replay owner fences the whole refresh, including the initial list await.
      admitted = captured.copy(replay = feed.begin())
      mutableState.value = mutableState.value.copy(approvalsReady = false)
    }
    val request = admitted ?: return
    scope.launch {
      try {
        val result =
          request(
            request,
            "sessions.list",
            buildJsonObject {
              put("limit", 30)
              put("includeGlobal", false)
              put("includeUnknown", false)
            },
          )
        val sessions =
          (result["sessions"] as? JsonArray).orEmpty().take(30).mapNotNull {
            val obj = it as? JsonObject ?: return@mapNotNull null
            val key = obj.text("key") ?: return@mapNotNull null
            WearDirectSession(key, (obj.text("displayName") ?: obj.text("label") ?: key).take(160), obj.text("agentId"))
          }
        if (!commit(request) {
            mutableState.value = mutableState.value.copy(sessions = sessions, error = null)
          }
        ) {
          return@launch
        }
        if (!subscribe(request)) return@launch
        loadHistory(request)
      } catch (error: CancellationException) {
        throw error
      } catch (_: Exception) {
        commit(request) { mutableState.value = mutableState.value.copy(error = "Could not refresh this conversation. Retry.") }
      }
    }
  }

  private suspend fun subscribe(request: RequestContext): Boolean {
    val selected = state.value
    val key = selected.sessionKey ?: return false
    val subscribed =
      request(
        request,
        "sessions.messages.subscribe",
        buildJsonObject {
          put("key", key)
          selected.sessionAgentId?.let { put("agentId", it) }
          put("includeApprovals", true)
        },
      )
    if (!commit(request) {
        // The subscription response owns routing, independently of approval replay validity.
        mutableState.value = mutableState.value.copy(sessionKey = subscribed.text("key") ?: key, sessionAgentId = subscribed.text("agentId"))
        val snapshot = subscribed["approvalReplay"] as? JsonObject
        if (subscribed.flag("subscribed") != true || snapshot == null || !feed.replay(snapshot)) {
          mutableState.value = mutableState.value.copy(error = "Approval replay is unavailable. Reconnect to refresh.", approvalsReady = false)
        } else {
          publishApprovals()
        }
      }
    ) {
      return false
    }
    state.value.resolving
      .values
      .toList()
      .forEach { attempt -> reconcileApproval(request.copy(approval = attempt), attempt.id) }
    return true
  }

  private suspend fun loadHistory(
    request: RequestContext,
    expectedChatRevision: Long? = null,
  ) {
    // Newer loads, admitted sends, send acknowledgements, and events supersede this snapshot.
    var admitted: Triple<String, String?, Long>? = null
    commit(request) {
      if (expectedChatRevision != null && chatRevision != expectedChatRevision) return@commit
      val key = mutableState.value.sessionKey ?: return@commit
      historyRevision += 1
      admitted = Triple(key, mutableState.value.sessionAgentId, historyRevision)
    }
    val (key, agentId, revision) = admitted ?: return
    val result =
      request(
        request,
        "chat.history",
        buildJsonObject {
          put("sessionKey", key)
          agentId?.let { put("agentId", it) }
          put("limit", 20)
          put("maxChars", 2000)
        },
      )
    val messages = (result["messages"] as? JsonArray).orEmpty().takeLast(20).mapNotNull(::directChatMessage)
    val inFlight = result["inFlightRun"] as? JsonObject
    commit(request) {
      if (revision == historyRevision) {
        mutableState.value =
          mutableState.value.copy(
            messages = messages,
            runId = inFlight?.text("runId"),
            streamText = inFlight?.text("text")?.take(4000),
          )
      }
    }
  }

  fun openReply(
    message: WearChatMessage,
    selection: WearDirectState,
  ): WearDirectReply {
    val captured = capture()
    var selected: JsonObject? = null
    if (captured != null) {
      commit(captured) {
        val state = mutableState.value
        if (selection.selected?.stableId != state.selected?.stableId ||
          selection.sessionKey != state.sessionKey || selection.sessionAgentId != state.sessionAgentId
        ) {
          return@commit
        }
        val key = state.sessionKey ?: return@commit
        val entry = message.entryId ?: return@commit
        selected =
          buildJsonObject {
            put("sessionKey", key)
            state.sessionAgentId?.let { put("agentId", it) }
            put("messageId", entry)
            put("maxChars", WearReplyText.MAX_TEXT_LENGTH)
          }
      }
    }
    val params = selected
    // A reader retains its physical lease and conversation, never a fresh route on each page.
    return WearDirectReply(message) { offset, revision ->
      when {
        captured == null || params == null -> {
          WearReplyTextPage(WearReplyTextStatus.Unavailable)
        }

        !commit(captured) {} -> {
          WearReplyTextPage(WearReplyTextStatus.Changed)
        }

        !captured.lease.supportsMethod("chat.message.get") -> {
          WearReplyTextPage(WearReplyTextStatus.Unsupported)
        }

        else -> {
          val result =
            try {
              request(captured, "chat.message.get", params)
            } catch (error: Exception) {
              if (error is CancellationException || commit(captured) {}) throw error
              return@WearDirectReply WearReplyTextPage(WearReplyTextStatus.Changed)
            }
          val page = projectWearFullReply(result, checkNotNull(message.entryId), captured.intent.toString() + ":" + captured.conversation + ":" + params, offset, revision)
          if (commit(captured) {}) page else WearReplyTextPage(WearReplyTextStatus.Changed)
        }
      }
    }
  }

  /** Returns false when the message was not taken (another send is still pending, wrong input owner, no session). */
  fun send(
    message: String,
    input: WearInputOwner,
  ): Boolean {
    val text = applySpokenDirectives(message.trim()).takeIf { it.isNotEmpty() && it.length <= MAX_SEND_CHARS } ?: return false
    val attempt =
      synchronized(lock) {
        val state = mutableState.value
        if (input != inputOwner() || state.pendingSend != null || state.sending || state.sendUnknown) return false
        val sessionKey = state.sessionKey ?: return false
        val note = spokenLog?.takeNoteForNextMessage().orEmpty()
        // Input can return before foreground reconnection is ready. Retain it without automatic replay.
        WearDirectSend(sessionKey, (note + text).take(MAX_SEND_CHARS), state.sessionAgentId).also {
          lastSendKey = it.key
          mutableState.value = state.copy(pendingSend = it, unansweredSend = null, error = null)
        }
      }
    send(attempt)
    return true
  }

  /**
   * Saves a spoken message and sends it, now or once connected, after any earlier unsent ones. Returns its key, or null
   * when there is nothing to send or no Gateway to send it to.
   */
  fun sendVoice(message: String): String? {
    val text = applySpokenDirectives(message.trim()).takeIf { it.isNotEmpty() && it.length <= MAX_SEND_CHARS } ?: return null
    val key =
      synchronized(lock) {
        val state = mutableState.value
        val gatewayId = state.selected?.stableId ?: return null
        val note = spokenLog?.takeNoteForNextMessage().orEmpty()
        val attempt = WearDirectSend(state.sessionKey.orEmpty(), (note + text).take(MAX_SEND_CHARS), state.sessionAgentId)
        outbox.add(attempt.queued(gatewayId))
        attempt.key
      }
    scope.launch {
      // A socket kept from the background can be silently dead; after a failed probe the new connection sends it.
      if (probeConnection()) pumpOutbox()
    }
    return key
  }

  suspend fun awaitVoiceDelivery(
    key: String,
    timeoutMillis: Long,
  ): WearVoiceDelivery {
    val settled =
      withTimeoutOrNull(timeoutMillis) {
        outbox.entries.first { entries -> entries.none { it.key == key && !it.held } }
      } ?: return WearVoiceDelivery.Waiting
    return if (settled.any { it.key == key }) WearVoiceDelivery.Held else WearVoiceDelivery.Delivered
  }

  /** Waits until no message can be sent without the user; true when some are still unsent at the timeout. */
  suspend fun awaitOutboxDelivery(timeoutMillis: Long): Boolean {
    if (stopped) return false
    withTimeoutOrNull(timeoutMillis) { outbox.entries.first { nextQueued() == null } }
    holdOverdueMessages()
    return !stopped && nextQueued() != null
  }

  fun scheduleOutboxDelivery() {
    if (!stopped && nextQueued() != null) WearOutboxJobService.schedule(context)
  }

  /** The user chose to send a held message after all. */
  fun sendQueued(key: String) {
    outbox.edit(key) { it.copy(queuedAtMillis = System.currentTimeMillis(), submittedAtMillis = null, held = false) }
    pumpOutbox()
  }

  fun discardQueued(key: String) {
    synchronized(lock) {
      val state = mutableState.value
      if (state.pendingSend?.key == key) {
        if (state.sending) return
        mutableState.value = state.copy(pendingSend = null, sendUnknown = false)
      }
      outbox.remove(key)
    }
    pumpOutbox()
  }

  private fun nextQueued(): WearQueuedMessage? = state.value.selected?.let { outbox.next(it.stableId, System.currentTimeMillis()) }

  private fun holdOverdueMessages() {
    if (outbox.holdOverdue(System.currentTimeMillis()) > 0) WearReplyNotifier(context).showUnsentMessage()
  }

  private fun WearDirectSend.queued(gatewayId: String) = WearQueuedMessage(key, gatewayId, sessionKey.ifEmpty { null }, agentId, message, System.currentTimeMillis())

  /** Sends the oldest queued message; its acknowledgement sends the next one. */
  private fun pumpOutbox() {
    holdOverdueMessages()
    val attempt =
      synchronized(lock) {
        if (mutableState.value.sending) return
        val current = mutableState.value.pendingSend
        if (current != null && outbox.entries.value.any { it.key == current.key && it.held }) {
          mutableState.value = mutableState.value.copy(pendingSend = null, sendUnknown = false)
        }
        val state = mutableState.value
        if (!state.connected) return
        val gatewayId = state.selected?.stableId ?: return
        if (state.pendingSend != null && state.pendingSend.key in outbox) return@synchronized state.pendingSend
        val next = nextQueued() ?: return
        // A parked typed message would block the queue: it goes first, or waits for the user if it may have arrived.
        val parked = state.pendingSend
        if (parked != null) outbox.addFirst(parked.queued(gatewayId).copy(held = state.sendUnknown))
        val entry = if (parked != null && !state.sendUnknown) parked.queued(gatewayId) else next
        val sessionKey = entry.sessionKey ?: state.sessionKey ?: return
        WearDirectSend(sessionKey, entry.message, entry.agentId, entry.key).also {
          lastSendKey = it.key
          mutableState.value = state.copy(pendingSend = it, sendUnknown = false, unansweredSend = null, error = null)
        }
      }
    send(attempt)
  }

  private fun retryQueuedLater(
    attempt: WearDirectSend,
    error: Exception,
  ) {
    val queued = attempt.key in outbox
    if (!queued && nextQueued() == null) return
    if (queued && error is GatewayRequestRejected && error.gatewayError.code != "UNAVAILABLE") {
      synchronized(lock) {
        val state = mutableState.value
        if (state.pendingSend === attempt) mutableState.value = state.copy(pendingSend = null, sending = false, sendUnknown = false)
        outbox.edit(attempt.key) { it.copy(held = true) }
      }
      WearReplyNotifier(context).showUnsentMessage()
      pumpOutbox()
      return
    }
    scope.launch {
      delay(OUTBOX_RETRY_MS)
      if (probeConnection()) pumpOutbox()
    }
  }

  private fun settleQueued(attempt: WearDirectSend) {
    outbox.entries.value.firstOrNull { it.key == attempt.key }?.let { entry ->
      val age = System.currentTimeMillis() - entry.queuedAtMillis
      // claw-home tools/watch_delivery.py reads this line.
      if (age > LATE_DELIVERY_MS) connectionLog("voice: delivered late seconds=${age / 1000}")
    }
    synchronized(lock) {
      // The route may have changed since the send, so the acknowledgement's own commit can have been refused.
      val state = mutableState.value
      if (state.pendingSend === attempt && attempt.key in outbox) {
        mutableState.value = state.copy(pendingSend = null, sending = false, sendUnknown = false)
      }
      outbox.remove(attempt.key)
    }
    pumpOutbox()
  }

  fun retrySend() {
    val attempt = synchronized(lock) { mutableState.value.pendingSend } ?: return
    send(attempt)
  }

  fun discardPendingSend(expected: WearDirectSend) {
    synchronized(lock) {
      val state = mutableState.value
      if (state.pendingSend !== expected || state.sending || state.sendUnknown) return
      mutableState.value = state.copy(pendingSend = null)
    }
  }

  private fun send(attempt: WearDirectSend) {
    // Synchronous admission when a current lease exists keeps the established ordering; otherwise input
    // returning from a system screen can beat the lease (or land mid-reconnect), so retry briefly before
    // leaving the message parked for a manual Retry.
    val request = capture()
    if (request != null && sendWith(attempt, request)) return
    scope.launch {
      repeat(LEASE_WAIT_ATTEMPTS) { attemptIndex ->
        delay(LEASE_WAIT_STEP_MS)
        val stillPending = synchronized(lock) { mutableState.value.pendingSend === attempt && !mutableState.value.sending }
        if (!stillPending) return@launch
        val retry = capture()
        if (retry != null && sendWith(attempt, retry)) return@launch
        if (attemptIndex == 0) android.util.Log.w("WearDirect", "chat.send waiting: lease ready=${retry != null}")
      }
      android.util.Log.w("WearDirect", "chat.send parked: no current request lease")
    }
  }

  /** Returns false when the route changed before the send was admitted, so the caller can retry. */
  private fun sendWith(
    attempt: WearDirectSend,
    request: RequestContext,
  ): Boolean {
    var admitted: Pair<Long, Long>? = null
    commit(request) {
      val state = mutableState.value
      if (state.pendingSend !== attempt || state.sending) return@commit
      historyRevision += 1
      mutableState.value = state.copy(sending = true, error = null)
      admitted = chatRevision to transcriptRevision
    }
    val (revision, transcript) = admitted ?: return false
    val firstSubmission = outbox.entries.value.any { it.key == attempt.key && it.submittedAtMillis == null }
    if (firstSubmission) outbox.edit(attempt.key) { it.copy(submittedAtMillis = System.currentTimeMillis()) }
    scope.launch {
      val result =
        try {
          request(
            request,
            "chat.send",
            buildJsonObject {
              put("sessionKey", attempt.sessionKey)
              attempt.agentId?.let { put("agentId", it) }
              put("message", attempt.message)
              put("idempotencyKey", attempt.key)
              put("deliver", false)
            },
          )
        } catch (error: Exception) {
          android.util.Log.w("WearDirect", "chat.send failed: ${error.javaClass.simpleName}: ${error.message}")
          commit(request) {
            val unknown = error !is GatewayRequestDefinitiveFailure
            mutableState.value =
              mutableState.value.copy(
                sending = false,
                sendUnknown = unknown,
                error = if (unknown) "Delivery is unconfirmed. Refresh history before retrying." else "Message was not accepted. Retry.",
              )
          }
          if (error is CancellationException) throw error
          if (firstSubmission && error is GatewayRequestDefinitiveFailure) outbox.edit(attempt.key) { it.copy(submittedAtMillis = null) }
          retryQueuedLater(attempt, error)
          return@launch
        }
      var reconcile = false
      commit(request) {
        // ACK settles delivery; newer chat events retain ownership of run state and history.
        val unchanged = chatRevision == revision
        val active = result.text("status") in setOf("started", "in_flight")
        val adoptRun = unchanged && active && attempt.sessionKey == mutableState.value.sessionKey
        // Transcript events can belong to another run. Settle the ACK, then read
        // fresh canonical state instead of treating an earlier snapshot as completion.
        reconcile = unchanged && (!active || transcriptRevision != transcript)
        if (adoptRun) historyRevision += 1
        mutableState.value =
          mutableState.value.copy(
            sending = false,
            pendingSend = null,
            sendUnknown = false,
            runId = if (adoptRun) result.text("runId") else mutableState.value.runId,
            error =
              mutableState.value.error ?: "This message's run ended or was cancelled. Check history before sending again.".takeIf {
                unchanged && mutableState.value.pendingSend === attempt && result.text("status") == "timeout"
              },
          )
      }
      settleQueued(attempt)
      if (reconcile) {
        try {
          loadHistory(request, expectedChatRevision = revision)
        } catch (error: CancellationException) {
          throw error
        } catch (_: Exception) {
          commit(request) { mutableState.value = mutableState.value.copy(error = "Could not refresh this conversation. Retry.") }
        }
      }
    }
    return true
  }

  fun abort() {
    val request = capture() ?: return
    var target: Triple<String, String?, String>? = null
    commit(request) {
      val state = mutableState.value
      val key = state.sessionKey ?: return@commit
      val run = state.runId ?: return@commit
      target = Triple(key, state.sessionAgentId, run)
    }
    val (key, agentId, run) = target ?: return
    scope.launch {
      try {
        // Exact-run sessions.abort also reaches recovered embedded owners without retargeting a replacement.
        request(
          request,
          "sessions.abort",
          buildJsonObject {
            put("key", key)
            agentId?.let { put("agentId", it) }
            put("runId", run)
          },
        )
        loadHistory(request)
      } catch (_: Exception) {
        commit(request) { mutableState.value = mutableState.value.copy(error = "Stop is unconfirmed. Refresh the conversation.") }
      }
    }
  }

  fun resolve(
    approval: WearApproval,
    decision: String,
  ) {
    val captured = capture() ?: return
    val attempt = WearApprovalAttempt(approval.id)
    var admitted = false
    commit(captured) {
      val state = mutableState.value
      if (state.approvalsReady && approval.id !in state.resolving &&
        approval.canResolve(decision, System.currentTimeMillis())
      ) {
        mutableState.value = state.copy(resolving = state.resolving + (approval.id to attempt))
        admitted = true
      }
    }
    if (!admitted) return
    val request = captured.copy(approval = attempt)
    scope.launch {
      try {
        val fresh =
          parseWearApproval(request(request, "approval.get", buildJsonObject { put("id", approval.id) })["approval"])
            ?: error("Invalid approval")
        check(fresh.id == approval.id && fresh.kind == approval.kind)
        if (!fresh.sameReview(approval) || !fresh.canResolve(decision, System.currentTimeMillis())) {
          commit(request) {
            feed.replace(fresh)
            mutableState.value = mutableState.value.copy(resolving = mutableState.value.resolving - approval.id)
            publishApprovals()
          }
          return@launch
        }
        val result =
          request(
            request,
            "approval.resolve",
            buildJsonObject {
              put("id", approval.id)
              put("kind", approval.kind)
              put("decision", decision)
            },
            onEnqueued = { attempt.submitted = true },
          )
        val terminal = parseWearApproval(result["approval"]) ?: error("Invalid approval result")
        check(terminal.id == approval.id && terminal.kind == approval.kind && terminal.status != "pending" && result.flag("applied") != null)
        commit(request) {
          feed.replace(terminal)
          mutableState.value = mutableState.value.copy(resolving = mutableState.value.resolving - approval.id)
          publishApprovals()
        }
      } catch (error: Exception) {
        commit(request) {
          mutableState.value =
            mutableState.value.copy(
              error = if (attempt.submitted) "Approval outcome is unconfirmed. Refresh to reconcile it." else "Could not review this approval. Retry.",
            )
        }
        if (error is CancellationException) throw error
      } finally {
        // Retirement can invalidate the lease while retaining conversation state. Only this
        // unsubmitted attempt may release its slot; an overlapping replacement owns its own.
        synchronized(lock) {
          if (!attempt.submitted && mutableState.value.resolving[attempt.id] === attempt) {
            mutableState.value = mutableState.value.copy(resolving = mutableState.value.resolving - attempt.id)
          }
        }
      }
    }
  }

  private suspend fun reconcileApproval(
    request: RequestContext,
    id: String,
  ) {
    try {
      val result = parseWearApproval(request(request, "approval.get", buildJsonObject { put("id", id) })["approval"]) ?: error("Invalid approval")
      check(result.id == id)
      commit(request) {
        feed.replace(result)
        mutableState.value = mutableState.value.copy(resolving = mutableState.value.resolving - id)
        publishApprovals()
      }
    } catch (error: CancellationException) {
      throw error
    } catch (_: Exception) {
      // One unavailable approval must remain visible without blocking canonical chat history.
      commit(request) { mutableState.value = mutableState.value.copy(error = "Approval outcome is unconfirmed. Refresh to reconcile it.") }
    }
  }

  private fun receive(
    intent: Long,
    event: String,
    payload: String?,
  ) {
    if (!current(intent)) return
    eventCounter.record(event, payload?.length ?: 0)
    val handlerStart = android.os.SystemClock.elapsedRealtime()
    if (event == "talk.event" || event == "chat" || event == "agent") talk.handleGatewayEvent(event, payload)
    val handlerMillis = android.os.SystemClock.elapsedRealtime() - handlerStart
    if (handlerMillis > SLOW_EVENT_HANDLER_MS) connectionLog("slow handler $event ${handlerMillis}ms")
    if (event == "seqGap") {
      synchronized(lock) {
        feed.begin()
        mutableState.value = mutableState.value.copy(approvalsReady = false)
      }
      refresh()
      return
    }
    val obj = payload?.let { runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull() } ?: return
    synchronized(lock) {
      if (generation != intent) return
      if (event == "session.approval") {
        parseWearApprovalTransition(obj)?.let(feed::accept)
        publishApprovals()
      } else if (event == "chat" && matchesSelectedSession(obj)) {
        val state = mutableState.value
        val message = directChatMessage(obj["message"])
        val terminal = obj.text("state") in setOf("final", "aborted", "error")
        if (obj.text("state") in setOf("aborted", "error")) message?.text?.let { spokenLog?.markUnsaved(it) }
        val run = obj.text("runId")
        val settlesRun = state.runId == null || state.runId == run
        // A displayed run and a newly submitted send can differ. Settling the former
        // must not fence the latter's ACK; foreign terminals still reconcile history.
        val ownsAcknowledgement = state.pendingSend?.let { it.key == run } ?: settlesRun
        if (!terminal || ownsAcknowledgement) chatRevision += 1
        historyRevision += 1
        mutableState.value =
          state.copy(
            streamText =
              when {
                !terminal -> message?.text
                settlesRun -> null
                else -> state.streamText
              },
            runId =
              when {
                !terminal -> run
                settlesRun -> null
                else -> state.runId
              },
            messages = if (terminal && message != null) (state.messages + message).takeLast(20) else state.messages,
          )
        val unanswered = run != null && run == lastSendKey && message == null && endedWithoutAnswer(obj)
        if (terminal) {
          scope.launch {
            val request = capture() ?: return@launch
            // The history can still hold an answer that the event did not carry, so it goes first.
            if (runCatching { loadHistory(request) }.isFailure || !unanswered) return@launch
            commit(request) { if (run == lastSendKey) mutableState.value = mutableState.value.copy(unansweredSend = run) }
          }
        }
      } else if ((event == "session.message" || (event == "sessions.changed" && obj.text("phase") == "message")) && matchesSelectedSession(obj)) {
        transcriptRevision += 1
        historyRevision += 1
        scope.launch { capture()?.let { runCatching { loadHistory(it) } } }
      }
    }
  }

  private fun matchesSelectedSession(event: JsonObject): Boolean {
    val selected = mutableState.value
    val key = event.text("sessionKey") ?: return false
    if (key != selected.sessionKey) return false
    // Unqualified keys are agent-local; only canonical agent keys identify their owner alone.
    val agentId = event.text("agentId")
    return if (agentId == null) key.startsWith("agent:") else agentId == selected.sessionAgentId
  }

  private fun publishApprovals() {
    mutableState.value =
      mutableState.value.copy(
        approvals = feed.approvals,
        approvalsReady = feed.ready,
        approvalsIncomplete = feed.incomplete,
      )
  }

  private fun current(intent: Long): Boolean = synchronized(lock) { generation == intent }

  private fun publish(
    intent: Long,
    update: WearDirectState.() -> WearDirectState,
  ) {
    synchronized(lock) { if (generation == intent) mutableState.value = mutableState.value.update() }
  }
}

// The Gateway's exact notice (MISSING_REPLY_NOTICE_TEXT). Its longer variant warns that actions may have run, and other
// errors are failures: the user is owed more than silence for those.
private const val NO_ANSWER_NOTICE = "No answer was returned. Ask again if you still need one."

private fun endedWithoutAnswer(chatEvent: JsonObject): Boolean =
  when (chatEvent.text("state")) {
    "final" -> true
    "error" -> chatEvent.text("errorMessage") == NO_ANSWER_NOTICE
    else -> false
  }

internal fun directChatMessage(value: kotlinx.serialization.json.JsonElement?): WearChatMessage? {
  val obj = value as? JsonObject ?: return null
  val role = obj.text("role")?.takeIf { it in setOf("user", "assistant", "system") } ?: return null
  val text = wearReplyText(obj, maxChars = 4001)
  if (text.isBlank()) return null
  val preview = text.take(4000).let { if (it.lastOrNull()?.isHighSurrogate() == true) it.dropLast(1) else it }
  return WearChatMessage(
    obj.text("id"),
    role,
    preview,
    obj.number("timestamp"),
    entryId = wearReplyEntryId(obj)?.takeIf { it.length <= 512 && !wearReplyIsSynthetic(obj) },
    textTruncated = preview != text || wearReplyIsTruncated(obj, 2000),
  )
}

private const val SLOW_EVENT_HANDLER_MS = 100L
private const val LIVENESS_TIMEOUT_MS = 3_000L

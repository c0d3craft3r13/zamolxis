package network.zamolxis.app.rns.host

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.util.Log
import androidx.core.content.ContextCompat
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import network.zamolxis.app.data.repository.IdentityRepository
import network.zamolxis.app.rns.api.RnsBackend
import network.zamolxis.app.rns.host.binder.ReticulumServiceBinder
import network.zamolxis.app.rns.host.di.ServiceModule
import network.zamolxis.app.rns.host.persistence.BackendInitializer
import network.zamolxis.app.rns.host.persistence.PeerActivityCollector
import network.zamolxis.app.rns.host.emission.CoverTrafficStarter
import network.zamolxis.app.rns.host.emission.EmissionPolicy
import network.zamolxis.app.rns.host.emission.NetworkChangeAnnouncer
import network.zamolxis.app.rns.host.emission.SafestInterface
import network.zamolxis.app.rns.host.persistence.PeerIdentityPrimer
import network.zamolxis.app.rns.host.persistence.ReticulumConfigSnapshot
import network.zamolxis.app.rns.host.rnode.KotlinRNodeBridge
import network.zamolxis.app.rns.host.rnode.RNodeOnlineStatusListener
import network.zamolxis.app.rns.host.usb.KotlinUSBBridge
import network.zamolxis.app.rns.host.usb.UsbConnectionListener
import network.zamolxis.app.rns.ipc.RnsBackendServer

/**
 * Background service that hosts the native Reticulum stack.
 * Runs as a foreground service for OOM protection and reliable BLE/socket I/O
 * while the main UI process may come and go.
 *
 * Architecture:
 * - This class is a thin lifecycle shell
 * - All business logic is delegated to specialized managers via ServiceModule
 * - Binder is a plain android.os.Binder liveness handle (no cross-process protocol calls)
 * - State is managed in ServiceState
 */
@AndroidEntryPoint
class ReticulumService : Service() {
    companion object {
        private const val TAG = "ReticulumService"

        // Actions for service control
        const val ACTION_START = "network.zamolxis.app.service.START"
        const val ACTION_STOP = "network.zamolxis.app.service.STOP"
        const val ACTION_RESTART_BLE = "network.zamolxis.app.RESTART_BLE"
        const val ACTION_UPDATE_NOTIFICATION = "network.zamolxis.app.service.UPDATE_NOTIFICATION"
        const val EXTRA_NETWORK_STATUS = "network_status"

        // Grace window for treating ACTION_STOP as a stale redelivery during an
        // Apply & Restart. The original STOP intent travels at most a few seconds
        // (the time between :reticulum dying and Android auto-restarting the FGS),
        // so 5s is plenty of headroom while still failing fast for genuine STOPs.
        private const val STALE_STOP_GRACE_MS = 5_000L

        /** Budget for the interface hot-add plus announce that follows a network change. */
        private const val NETWORK_CHANGE_ANNOUNCE_TIMEOUT_MS = 10_000L
    }

    /**
     * Injected RnsBackend implementation. The flavor-specific HostBackendModule
     * in src/{kotlinBackend,pythonBackend}/ provides the concrete instance —
     * [NativeRnsBackend] on the kotlinBackend flavor, a Chaquopy-backed impl on
     * the pythonBackend flavor (Phase B).
     */
    @Inject lateinit var rnsBackend: RnsBackend

    /**
     * Self-initializer that reads the snapshot UI persisted on its last
     * successful `initialize()` and re-drives the backend through the same
     * path. Lets `:reticulum` come back up under START_STICKY without needing
     * the UI process alive to feed it config.
     */
    @Inject lateinit var backendInitializer: BackendInitializer

    /**
     * Loads known contacts' public keys into the identity cache once the stack
     * is up. Without them an inbound message's signature cannot be checked at
     * all, and an unchecked message is one anyone can put a contact's name on.
     */
    @Inject lateinit var peerIdentityPrimer: PeerIdentityPrimer

    /**
     * Sends messages that say nothing, to contacts, where there is enough other
     * traffic for them to be lost in — never over a radio, never under silence.
     */
    @Inject lateinit var coverTraffic: CoverTrafficStarter

    /** Supplies the name a network-change announce goes out under. */
    @Inject lateinit var identityRepository: IdentityRepository

    // Coroutine scope for background tasks
    // Uses Dispatchers.Default for CPU-bound work (JSON parsing, orchestration)
    // SupervisorJob ensures child coroutine failures don't cancel the entire service
    private val serviceScope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    // Managers container (initialized in onCreate)
    private lateinit var managers: ServiceModule.ServiceManagers

    /** Keeps the mesh on the real local network when a VPN owns the default route. */
    private val localNetworkBinder by lazy {
        network.zamolxis.app.rns.host.manager
            .LocalNetworkBinder(this)
    }

    // Local binder returned from onBind() — liveness handle only, no protocol calls.
    // Retained internally so existing managers (BleCoordinator, NetworkChangeManager
    // callbacks below) can call binder.restartAutoInterface() / announceLxmfDestination() /
    // shutdown() / isInitialized() through the legacy in-process Java surface. A.10
    // routes those calls through `rnsBackend` directly and deletes this property.
    private lateinit var binder: ReticulumServiceBinder

    // Cross-process AIDL stub. Lazily constructed on the first onBind() so we
    // don't pay the construction cost (and the rnsBackend dependency wiring) in
    // the rare case the service runs only via startService (no bindService caller).
    private var aidlServer: RnsBackendServer? = null

    // Process-start timestamp used to detect stale ACTION_STOP redeliveries during
    // an Apply & Restart cycle. See onStartCommand's ACTION_STOP branch for the
    // full rationale. SystemClock.elapsedRealtime is monotonic and includes
    // sleep, so this is robust to wall-clock changes.
    private val processStartElapsedRealtimeMs: Long = android.os.SystemClock.elapsedRealtime()

    override fun onCreate() {
        super.onCreate()
        Log.d(TAG, "Service created")

        // A.10: Confirm the local backend resolved in `:reticulum`. Touching
        // the @Inject field triggered eager Hilt construction during
        // super.onCreate() — the log line just makes that visible in logcat
        // so on-device verification can grep for it. The DEBUG-only ctor
        // assertion in ChaquopyRnsBackend / NativeRnsBackend already throws
        // if the construction landed in the wrong process; this log is the
        // success signal.
        Log.i(
            TAG,
            "Pre-warmed RnsBackend in :reticulum pid=${android.os.Process.myPid()} " +
                "-> ${rnsBackend::class.simpleName}",
        )

        // Initialize all managers via dependency injection
        // Provide callbacks for health monitoring and network changes
        managers =
            ServiceModule.createManagers(
                context = this,
                scope = serviceScope,
                onNetworkChanged = ::onNetworkChanged,
            )

        // Install one lifecycle-owned protocol activity collector before backend
        // initialization, so non-replaying events cannot race startup.
        PeerActivityCollector(rnsBackend, managers.persistenceManager).start(serviceScope)

        // Load contact public keys into the identity cache the moment the stack
        // is ready, so an inbound message's signature can actually be checked.
        // Installed here, before initialization, for the same reason as the line
        // above: the status transition it waits on must not be able to fire
        // before the watcher is attached.
        peerIdentityPrimer.start(rnsBackend, serviceScope)

        // Cover traffic measures before it decides and asks the emission policy
        // before it measures, so starting it here — before the stack is up —
        // costs nothing: until a path exists there is nowhere it may send.
        coverTraffic.start(rnsBackend, serviceScope)

        // Create notification channel
        managers.notificationManager.createNotificationChannel()

        // Wire RNode disconnect notifications. ServiceNotificationManager.
        // updateRNodeStatus already owns the heads-up alert (CHANNEL_ID_RNODE,
        // IMPORTANCE_HIGH) and the foreground-notification text suffix; we
        // just need to fire it on the right signals. v0.10.x wired this in
        // ReticulumServiceBinder.kt:235-243; dual-build never carried it
        // over, so RNode disconnect was silent across both backends.
        //
        // BLE / Classic path: ZamolxisRNodeInterface._set_online (Python)
        // calls kotlin_bridge.notifyOnlineStatusChanged on every connect /
        // disconnect, which fans out to our listener here.
        //
        // USB path: KotlinUSBBridge owns a BroadcastReceiver for
        // ACTION_USB_DEVICE_DETACHED (already exists) and fires
        // UsbConnectionListener callbacks. We track hasActiveUsbRNode so we
        // only post the notification for disconnects that follow a real
        // RNode-mode USB attach — onUsbConnected only fires for SUPPORTED_VIDS
        // (FTDI / CP210x / etc.) so a non-RNode charger pull doesn't trigger
        // a spurious notification. Interface name is the placeholder
        // "RNode (USB)" rather than the configured InterfaceConfig name —
        // querying the interfaces DB from here would require a cross-module
        // dep we don't currently have, and the user only ever has one USB
        // RNode plugged in at a time on a phone in practice.
        KotlinRNodeBridge.getInstance(this).addOnlineStatusListener(
            object : RNodeOnlineStatusListener {
                override fun onRNodeOnlineStatusChanged(
                    isOnline: Boolean,
                    interfaceName: String,
                ) {
                    Log.d(TAG, "RNode online status changed: [$interfaceName] online=$isOnline")
                    managers.notificationManager.updateRNodeStatus(isOnline, interfaceName)
                }
            },
        )
        val usbBridge = KotlinUSBBridge.getInstance(this)
        // Seed hasActiveUsbRNode from devices already attached when the
        // service starts. Without this, an RNode plugged in BEFORE the
        // service starts (typical: user plugs cable, then launches app)
        // gets no notification on unplug because ACTION_USB_DEVICE_ATTACHED
        // fired before our BroadcastReceiver was registered, leaving the
        // flag false and the disconnect path guarded out. Verified on Fold
        // tonight: "USB device disconnected unexpectedly: 1002" with
        // connectedDeviceId=null and no preceding onUsbConnected.
        var hasActiveUsbRNode = usbBridge.getConnectedUsbDevices().isNotEmpty()
        usbBridge.addConnectionListener(
            object : UsbConnectionListener {
                override fun onUsbConnected(deviceId: Int) {
                    // Supported-VID USB device attached. Mark that we have a
                    // USB RNode candidate and dismiss any stale disconnect
                    // notification from a previous cable pull.
                    hasActiveUsbRNode = true
                    managers.notificationManager.updateRNodeStatus(true, "RNode (USB)")
                }

                override fun onUsbDisconnected(deviceId: Int) {
                    // Only post the notification if we previously saw a
                    // supported-VID attach in this process lifetime (either
                    // via onUsbConnected mid-flight, or via the
                    // getConnectedUsbDevices() seed at startup); avoids
                    // spurious notifications for non-RNode USB devices.
                    if (hasActiveUsbRNode) {
                        hasActiveUsbRNode = false
                        Log.d(TAG, "USB RNode detached: deviceId=$deviceId")
                        managers.notificationManager.updateRNodeStatus(false, "RNode (USB)")
                    }
                }

                // Permission grants and denials are surfaced by KotlinUSBBridge
                // for the USB-driver layer but the service has no notification
                // surface tied to them — RNode detach is the load-bearing event.
                override fun onUsbPermissionGranted(deviceId: Int) = Unit

                override fun onUsbPermissionDenied(deviceId: Int) = Unit
            },
        )

        // Restore the last persisted network status written by the app process. If Android
        // restarted the :reticulum process on its own (START_STICKY), the native stack in
        // the app process is still READY, and without this restore the first notification
        // would flash "Disconnected" with no one around to push a fresh update.
        managers.settingsAccessor.getLastNetworkStatus()?.let { status ->
            managers.state.networkStatus.set(status)
        }

        // CRITICAL: Start foreground immediately in onCreate to prevent being killed
        // before onStartCommand or onBind are called. This is the earliest safe point.
        managers.notificationManager.startForeground(this)
        Log.d(TAG, "Foreground service started in onCreate")

        // CRITICAL: Acquire wake lock early to prevent CPU sleep during initialization.
        //
        // The multicast lock is skipped only where something else takes it: the
        // Kotlin backend acquires one per AutoInterface (MulticastLockHelper, via
        // NativeInterfaceFactory) and releases it when the last one stops, which
        // saves battery while no AutoInterface is running. Nothing does that on
        // the Python backend, and without the lock Android's Wi-Fi driver drops
        // multicast that is not addressed to this device — AutoInterface then
        // logs "No multicast echoes received on wlan0" forever and never finds a
        // peer on the local network. Observed on a Motorola Edge 60 Pro: 24 such
        // errors in one capture, zero AutoInterface peers.
        managers.lockManager.skipMulticastLock = BuildConfig.RNS_BACKEND_MANAGES_MULTICAST_LOCK
        managers.lockManager.acquireAll()

        // With a VPN up, every socket this process opens defaults into the
        // tunnel and AutoInterface stops hearing its own multicast echoes — see
        // LocalNetworkBinder. Pin to the real local network before the stack
        // brings its interfaces up.
        localNetworkBinder.bindIfVpnActive()
        Log.d(TAG, "Wake locks acquired in onCreate")

        // Clean up stale announces (>30 days old) on each service lifecycle
        managers.persistenceManager.cleanupStaleAnnounces()

        // Create binder returned from onBind(). No cross-process protocol calls flow
        // through here anymore — it's just a liveness handle for bindService consumers.
        binder =
            ServiceModule.createBinder(
                managers = managers,
                onShutdown = {
                    Log.d(TAG, "Reticulum shutdown complete")
                },
            )

        // Watch connectivity from here on. The callback reacquires the wake and
        // multicast locks Android drops across a network change and re-announces
        // over the new interface; onNetworkChanged() early-returns until the
        // binder reports Reticulum initialized, which is why this starts after
        // the binder exists rather than earlier in onCreate. Until this call was
        // added nothing ever started the manager -- only stop() was wired, so a
        // Wi-Fi switch silently left the stack on dead locks and never announced.
        managers.networkChangeManager.start()

        // A.10 follow-up: self-init from snapshot if UI isn't around to drive
        // initialize() (OOM restart, force-stop recovery). No-op on first run
        // (no snapshot yet). Idempotent if UI races us — `runtime.start()`
        // already early-returns when running.
        //
        // Apply-in-progress gate: when InterfaceConfigManager is mid-restart
        // (is_applying_config=true), the on-disk snapshot is STALE relative to
        // what the UI is about to push via initialize(). Running the snapshot
        // self-init here would (a) bring the stack up on the old interface
        // list, and (b) race with the UI's incoming initialize() such that
        // PythonRnsRuntime.start sees running=true on the second call and
        // silently drops the FRESH config. Skip self-init and let the UI drive.
        val isApplyingConfig =
            getSharedPreferences("zamolxis_prefs", MODE_PRIVATE)
                .getBoolean("is_applying_config", false)
        if (isApplyingConfig) {
            Log.i(TAG, "Skipping snapshot self-init — apply-in-progress; UI will drive initialize()")
        } else {
            serviceScope.launch {
                backendInitializer.initializeFromSnapshot(rnsBackend)
            }
        }
    }

    /**
     * Announce because the network changed — really announce, this time.
     *
     * The binder method this used to call is a no-op left over from when
     * announces moved out of the service, so nothing was emitted while the
     * timestamps were written regardless. Going through the backend the service
     * already holds is what the binder's own comment says should happen.
     */
    private fun networkChangeAnnouncer() =
        NetworkChangeAnnouncer(
            emissions = EmissionPolicy(this),
            displayName = { identityRepository.getActiveIdentitySync()?.displayName },
            announce = { name ->
                // Safest interface this device has, not simply whichever is first.
                // An announce publishes the identity's public key in the clear, so
                // the interface decides who is handed it.
                val snapshot = ReticulumConfigSnapshot.read(this)
                val configured = snapshot?.configWithoutKey?.enabledInterfaces
                val over = SafestInterface.among(configured.orEmpty())
                rnsBackend.core.triggerAutoAnnounce(name, over)
            },
            recordAnnounced = { at ->
                // Tell the app process's AutoAnnounceManager to reset its timer —
                // only now that something actually went out.
                managers.settingsAccessor.saveNetworkChangeAnnounceTime(at)
                managers.settingsAccessor.saveLastAutoAnnounceTime(at)
            },
        )

    /**
     * Hot-add new interfaces and re-announce when the network changes.
     *
     * Runs on `serviceScope` rather than the callback thread: blocking a
     * ConnectivityManager callback invites Android's watchdog to kill the
     * service, which surfaces later as "Service not bound".
     *
     * The hot-add call that used to run first is a no-op: `restartAutoInterface`
     * was hollowed out when interface handling left the service, and the comment
     * that once described it outlived the behaviour. It is kept only so the
     * ordering is obvious if it is ever filled back in — the announce below is
     * what actually happens now.
     */
    private fun onNetworkChanged() {
        Log.d(TAG, "Network changed - restarting AutoInterface and triggering LXMF announce")
        if (!::binder.isInitialized || !binder.isInitialized()) {
            Log.d(TAG, "Skipping announce - Reticulum not yet initialized")
            return
        }
        serviceScope.launch {
            try {
                val announced =
                    withTimeout(NETWORK_CHANGE_ANNOUNCE_TIMEOUT_MS) {
                        binder.restartAutoInterface()
                        networkChangeAnnouncer().announceOnNetworkChange()
                    }
                if (!announced) {
                    Log.i(TAG, "Network changed; no announce went out")
                }
            } catch (_: TimeoutCancellationException) {
                Log.w(TAG, "LXMF announce timed out on network change")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to announce on network change", e)
            }
        }
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        Log.d(TAG, "Service started with action: ${intent?.action}")

        // If the user explicitly shut down the service, don't allow START_STICKY or
        // scheduleServiceRestart() to bring it back. Check flag and stop immediately.
        val isUserShutdown =
            getSharedPreferences("zamolxis_prefs", MODE_PRIVATE)
                .getBoolean("is_user_shutdown", false)
        val isUserShutdownRestart = isUserShutdown && intent?.action != ACTION_STOP && intent?.action != ACTION_START

        // CRITICAL: Always return START_STICKY to ensure Android restarts the service if killed.
        // Previously returned START_NOT_STICKY when managers weren't initialized, which meant
        // the service wouldn't restart after being killed during the initialization race window.
        val notInitialized = !::managers.isInitialized || !::binder.isInitialized

        if (isUserShutdownRestart || notInitialized) {
            return if (isUserShutdownRestart) {
                Log.i(TAG, "User shutdown flag set - stopping service instead of restarting")
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                START_NOT_STICKY
            } else {
                Log.w(TAG, "onStartCommand called before onCreate completed - will retry after init")
                START_STICKY
            }
        }

        when (intent?.action) {
            ACTION_START -> {
                // Clear user shutdown flag — this is an intentional start (app launch or restart)
                getSharedPreferences("zamolxis_prefs", MODE_PRIVATE)
                    .edit()
                    .putBoolean("is_user_shutdown", false)
                    .apply()

                // Reinforce foreground service with notification (may already be started in onCreate)
                managers.notificationManager.startForeground(this)
            }
            ACTION_STOP -> {
                // Apply-in-progress gate: when the UI is mid-apply, the ACTION_STOP we
                // ourselves sent in InterfaceConfigManager.applyInterfaceChanges Step 4
                // targets the OLD :reticulum pid. Android, however, has no way to drop
                // an in-flight startForegroundService intent if the receiver dies first
                // — the intent gets requeued onto whichever :reticulum process spawns
                // next (via START_STICKY auto-restart of the crashed service). That
                // stale STOP then System.exits the freshly-spawned process before it
                // can bind for the UI's pending initialize(), surfacing as the
                // "Failed to initialize Reticulum: Backend not ready" toast in the
                // Apply & Restart dialog (punch-list item 10).
                //
                // The fix: when is_applying_config is set on a NEWLY-spawned service
                // (process is younger than the stale STOP could possibly target), treat
                // ACTION_STOP as a redelivery and consume the startId without exiting.
                // The UI driving the apply will send its own ACTION_START + initialize()
                // shortly. The genuine non-apply STOP path (user-initiated shutdown,
                // user-toggled service kill) is unaffected because is_applying_config
                // is false in those scenarios.
                val isApplyingConfig =
                    getSharedPreferences("zamolxis_prefs", MODE_PRIVATE)
                        .getBoolean("is_applying_config", false)
                val processAgeMs = android.os.SystemClock.elapsedRealtime() - processStartElapsedRealtimeMs
                if (isApplyingConfig && processAgeMs < STALE_STOP_GRACE_MS) {
                    Log.w(
                        TAG,
                        "Ignoring ACTION_STOP: apply-in-progress and process is only " +
                            "${processAgeMs}ms old (likely a redelivery of the STOP that " +
                            "killed the prior :reticulum pid during Apply & Restart)",
                    )
                    // Consume the startId so Android doesn't see an outstanding start
                    // request when we eventually do exit. We deliberately do NOT call
                    // System.exit — the snapshot self-init in onCreate is already in
                    // flight and the UI will follow up with its own initialize.
                    return START_STICKY
                }

                // Shutdown and stop service
                Log.d(TAG, "Received ACTION_STOP - forcing process exit")

                // Remove notification before anything else so System.exit(0) can't leave a
                // lingering entry in the shade.
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()

                // Stop BLE immediately on the Main thread before process exit, since
                // System.exit(0) will kill the process before any async cleanup runs.
                if (::managers.isInitialized) {
                    try {
                        managers.bleCoordinator.stopImmediate()
                    } catch (e: Exception) {
                        Log.w(TAG, "Error during BLE immediate shutdown", e)
                    }
                }

                try {
                    binder.shutdown()
                } catch (e: Exception) {
                    Log.w(TAG, "Error during shutdown cleanup (process exiting anyway)", e)
                }

                // Force process exit to ensure service truly stops even with active bindings
                // This is safe because we're in a separate :reticulum process
                System.exit(0)
            }
            ACTION_RESTART_BLE -> {
                // Restart BLE interface after permissions granted
                handleRestartBle(intent)
            }
            ACTION_UPDATE_NOTIFICATION -> {
                val status = intent.getStringExtra(EXTRA_NETWORK_STATUS)
                if (status != null) {
                    managers.state.networkStatus.set(status)
                    managers.notificationManager.updateNotification(status)
                }
            }
        }

        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder {
        Log.d(TAG, "Service bound")

        // Guard against calls before onCreate completes
        if (!::managers.isInitialized || !::binder.isInitialized) {
            Log.e(TAG, "onBind called before onCreate completed")
            throw IllegalStateException("Service not initialized")
        }

        // Start as foreground when first client binds
        managers.notificationManager.startForeground(this)

        // A.8: Return the cross-process AIDL stub instead of the legacy liveness
        // binder. The UI process wraps this binder in `RnsBackendClient.connect()`
        // and reaches the backend through the typed RnsBackend / sub-interface
        // surface. The legacy `binder` field above is still constructed (in
        // onCreate) because in-process service managers (NetworkChangeManager,
        // BleCoordinator) call its `restartAutoInterface` / `announceLxmfDestination`
        // helpers via direct Java calls — A.10 rewires those to use `rnsBackend`.
        return aidlServer ?: RnsBackendServer(
            impl = rnsBackend,
            scope = serviceScope,
            // Shared app cache (same UID as the UI process) for staging
            // out-of-band inbound fields blobs; see FieldsBlob / IRnsMessageCallback.
            cacheDir = cacheDir,
        ).also {
            aidlServer = it
        }
    }

    override fun onRebind(intent: Intent?) {
        Log.d(TAG, "Service rebound")
        if (::managers.isInitialized) {
            managers.notificationManager.startForeground(this)
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        Log.d(TAG, "Service unbound")

        // CRITICAL: Reinforce foreground status when all clients disconnect.
        // This ensures the service stays protected even when no clients are bound.
        // The service should continue running in foreground to receive messages.
        if (::managers.isInitialized) {
            managers.notificationManager.startForeground(this)
            Log.d(TAG, "Reinforced foreground status after unbind")
        }

        // Return true to allow rebinding without destroying the service
        return true
    }

    override fun onDestroy() {
        super.onDestroy()
        Log.d(TAG, "Service destroyed")

        // Clean up all resources (if initialized)
        if (::managers.isInitialized) {
            managers.notificationManager.resetSyncNotification()
            managers.networkChangeManager.stop()
            managers.lockManager.releaseAll()
            // Safety net: stop BLE if not already stopped by ACTION_STOP
            managers.bleCoordinator.stopImmediate()
        }
        serviceScope.cancel()

        // Only schedule restart if the user didn't explicitly shut down the service
        val isUserShutdown =
            getSharedPreferences("zamolxis_prefs", MODE_PRIVATE)
                .getBoolean("is_user_shutdown", false)
        if (isUserShutdown) {
            Log.d(TAG, "User shutdown flag set - skipping service restart")
        } else {
            // Schedule explicit service restart (Sideband-inspired auto-restart)
            // This ensures service comes back up even if Android delays START_STICKY restart
            scheduleServiceRestart()
        }
    }

    /**
     * Schedule explicit service restart.
     * Inspired by Sideband's auto-restart pattern in PythonService.java.
     */
    private fun scheduleServiceRestart() {
        try {
            val restartIntent =
                Intent(applicationContext, ReticulumService::class.java).apply {
                    action = ACTION_START
                }
            // Start foreground service - Android will handle queueing if process is dying
            ContextCompat.startForegroundService(applicationContext, restartIntent)
            Log.d(TAG, "Service restart scheduled")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to schedule service restart", e)
            // START_STICKY should still trigger restart eventually
        }
    }

    /**
     * Handle BLE restart intent with optional test mode configuration.
     */
    private fun handleRestartBle(intent: Intent) {
        Log.d(TAG, "Received ACTION_RESTART_BLE - restarting BLE interface")
        Log.d(TAG, "Intent extras: ${intent.extras?.keySet()?.joinToString()}")

        serviceScope.launch {
            try {
                val bridge = managers.bleCoordinator.getBridge()

                // Test mode: Initialize bridge with UUIDs from intent extras
                // This solves the cross-process singleton issue in instrumented tests
                val testServiceUuid = intent.getStringExtra("test_service_uuid")
                Log.d(TAG, "testServiceUuid = $testServiceUuid")

                if (testServiceUuid != null) {
                    val testRxCharUuid = intent.getStringExtra("test_rx_char_uuid")!!
                    val testTxCharUuid = intent.getStringExtra("test_tx_char_uuid")!!
                    val testIdentityCharUuid = intent.getStringExtra("test_identity_char_uuid")!!

                    Log.d(TAG, "Test mode - initializing BLE with UUIDs from intent extras")
                    bridge.start(testServiceUuid, testRxCharUuid, testTxCharUuid, testIdentityCharUuid)
                }

                bridge.restart()
                Log.d(TAG, "BLE restart complete")
            } catch (e: Exception) {
                Log.e(TAG, "Error restarting BLE interface", e)
            }
        }
    }
}

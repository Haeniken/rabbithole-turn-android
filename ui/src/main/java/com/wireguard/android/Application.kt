/*
 * Copyright © 2017-2025 WireGuard LLC. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package com.wireguard.android

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.StrictMode
import android.os.StrictMode.ThreadPolicy
import android.os.StrictMode.VmPolicy
import android.util.Log
import androidx.appcompat.app.AppCompatDelegate
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStoreFile
import com.google.android.material.color.DynamicColors
import com.wireguard.android.backend.Backend
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.TurnBackend
import com.wireguard.android.backend.WgQuickBackend
import com.wireguard.android.activity.CaptchaActivity
import com.wireguard.android.configStore.FileConfigStore
import com.wireguard.android.model.TunnelManager
import com.wireguard.android.routing.RoutingListManager
import com.wireguard.android.routing.RoutingListUpdateWorker
import com.wireguard.android.routing.DnsPrivacySettings
import com.wireguard.android.sharing.SharingController
import com.wireguard.android.subscription.SubscriptionManager
import com.wireguard.android.subscription.SubscriptionStore
import com.wireguard.android.subscription.SubscriptionUpdateWorker
import com.wireguard.android.turn.ConnectionStateMachine
import com.wireguard.android.turn.TurnProxyManager
import com.wireguard.android.turn.TurnSettingsStore
import com.wireguard.android.updater.Updater
import com.wireguard.android.util.RootShell
import com.wireguard.android.util.PowerPolicySettings
import com.wireguard.android.util.ToolsInstaller
import com.wireguard.android.util.TurnUserAgentSettings
import com.wireguard.android.util.UserKnobs
import com.wireguard.android.util.applicationScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.lang.ref.WeakReference
import java.util.Locale

class Application : android.app.Application() {
    private val futureBackend = CompletableDeferred<Backend>()
    private val coroutineScope = CoroutineScope(Job() + Dispatchers.Main.immediate)
    private var backend: Backend? = null
    private lateinit var rootShell: RootShell
    private lateinit var preferencesDataStore: DataStore<Preferences>
    private lateinit var toolsInstaller: ToolsInstaller
    private lateinit var tunnelManager: TunnelManager
    private lateinit var turnProxyManager: TurnProxyManager
    private val connectionStateMachine = ConnectionStateMachine()
    private lateinit var routingListManager: RoutingListManager
    private lateinit var subscriptionManager: SubscriptionManager
    private lateinit var subscriptionStore: SubscriptionStore

    override fun attachBaseContext(context: Context) {
        super.attachBaseContext(context)
        if (BuildConfig.MIN_SDK_VERSION > Build.VERSION.SDK_INT) {
            val intent = Intent(Intent.ACTION_MAIN)
            intent.addCategory(Intent.CATEGORY_HOME)
            intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
            System.exit(0)
        }
    }

    private suspend fun determineBackend(): Backend {
        var backend: Backend? = null
        if (UserKnobs.enableKernelModule.first() && WgQuickBackend.hasKernelSupport()) {
            try {
                rootShell.start()
                val wgQuickBackend = WgQuickBackend(applicationContext, rootShell, toolsInstaller)
                wgQuickBackend.setMultipleTunnels(UserKnobs.multipleTunnels.first())
                backend = wgQuickBackend
                UserKnobs.multipleTunnels.onEach {
                    wgQuickBackend.setMultipleTunnels(it)
                }.launchIn(coroutineScope)
            } catch (ignored: Exception) {
            }
        }
        if (backend == null) {
            backend = GoBackend(applicationContext)
            GoBackend.setAlwaysOnCallback { get().applicationScope.launch { get().tunnelManager.restoreState(true) } }
        }
        return backend
    }

    override fun onCreate() {
        Log.i(TAG, USER_AGENT)
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && android.app.Application.getProcessName().endsWith(":vk_login")) {
            android.webkit.WebView.setDataDirectorySuffix("vk_login")
            return // This process owns only the temporary VK login browser.
        }
        DynamicColors.applyToActivitiesIfAvailable(this)
        rootShell = RootShell(applicationContext)
        toolsInstaller = ToolsInstaller(applicationContext, rootShell)
        preferencesDataStore = PreferenceDataStoreFactory.create { applicationContext.preferencesDataStoreFile("settings") }
        PowerPolicySettings.observe(preferencesDataStore, coroutineScope)
        DnsPrivacySettings.observe(preferencesDataStore, coroutineScope)
        SharingController.initialize(applicationContext, preferencesDataStore, coroutineScope)
        TurnUserAgentSettings.observe(preferencesDataStore, coroutineScope)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            runBlocking {
                AppCompatDelegate.setDefaultNightMode(if (UserKnobs.darkTheme.first()) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO)
            }
            UserKnobs.darkTheme.onEach {
                val newMode = if (it) {
                    AppCompatDelegate.MODE_NIGHT_YES
                } else {
                    AppCompatDelegate.MODE_NIGHT_NO
                }
                if (AppCompatDelegate.getDefaultNightMode() != newMode) {
                    AppCompatDelegate.setDefaultNightMode(newMode)
                }
            }.launchIn(coroutineScope)
        } else {
            AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        }
        routingListManager = RoutingListManager(applicationContext, preferencesDataStore)
        subscriptionStore = SubscriptionStore(applicationContext)
        tunnelManager = TunnelManager(
            FileConfigStore(applicationContext),
            TurnSettingsStore(applicationContext),
            subscriptionStore,
            connectionStateMachine,
        )
        // Load wg-go library BEFORE creating TurnProxyManager to avoid UnsatisfiedLinkError
        com.wireguard.android.util.SharedLibraryLoader.loadSharedLibrary(applicationContext, "wg-go")
        turnProxyManager = TurnProxyManager(applicationContext, connectionStateMachine)
        TurnBackend.setVkAccountExpiredHandler { generation ->
            com.wireguard.android.turn.VkAccountActions.onSessionRejected(applicationContext, generation)
        }
        GoBackend.setVpnServiceLifecycleCallback { reason ->
            turnProxyManager.onVpnServiceTerminated(reason)
            SharingController.onVpnStateChanged()
        }
        subscriptionManager = SubscriptionManager(applicationContext, subscriptionStore)
        
        // Register captcha handler for TURN proxy (fallback when automatic solving fails)
        TurnBackend.setCaptchaHandler { redirectUri ->
            Log.d(TAG, "Captcha handler invoked, showing CaptchaActivity")
            val previous = connectionStateMachine.state.value
            val session = previous.tunnelName?.let {
                ConnectionStateMachine.Session(previous.generation, it)
            }
            val stateWasCaptured = session != null && connectionStateMachine.transition(
                session,
                ConnectionStateMachine.Phase.CAPTCHA_REQUIRED,
            )
            CaptchaActivity.solveCaptcha(applicationContext, redirectUri).also { token ->
                if (session != null && stateWasCaptured && connectionStateMachine.isCurrent(session)) {
                    if (token.isNotEmpty()) {
                        connectionStateMachine.transition(session, previous.phase)
                    } else if (previous.phase in ConnectionStateMachine.CONNECTED_PHASES) {
                        connectionStateMachine.transition(
                            session,
                            ConnectionStateMachine.Phase.DEGRADED,
                            "Captcha was not completed",
                        )
                    }
                }
            }
        }
        
        tunnelManager.onCreate()
        // App and geodata maintenance start together. Missing geodata is still downloaded only
        // on the first ru-direct connection (or by explicit manual request).
        coroutineScope.launch(Dispatchers.IO) {
            val powerPolicy = PowerPolicySettings.load(preferencesDataStore)
            RoutingListUpdateWorker.configureAtStartup(
                applicationContext,
                routingListManager.hasData(),
                powerPolicy,
            )
            SubscriptionUpdateWorker.configureAtStartup(applicationContext, powerPolicy)
        }
        coroutineScope.launch(Dispatchers.IO) {
            try {
                backend = determineBackend()
                futureBackend.complete(backend!!)
            } catch (e: Throwable) {
                Log.e(TAG, Log.getStackTraceString(e))
            }
        }
        Updater.monitorForUpdates()

        if (BuildConfig.DEBUG) {
            StrictMode.setVmPolicy(VmPolicy.Builder().detectAll().penaltyLog().build())
            StrictMode.setThreadPolicy(ThreadPolicy.Builder().detectAll().penaltyLog().build())
        }
    }

    override fun onTerminate() {
        SharingController.onVpnStateChanged()
        coroutineScope.cancel()
        super.onTerminate()
    }

    companion object {
        val USER_AGENT = String.format(Locale.ENGLISH, "WireGuard/%s (Android %d; %s; %s; %s %s; %s; %s)", BuildConfig.VERSION_NAME, Build.VERSION.SDK_INT, if (Build.SUPPORTED_ABIS.isNotEmpty()) Build.SUPPORTED_ABIS[0] else "unknown ABI", Build.BOARD, Build.MANUFACTURER, Build.MODEL, Build.FINGERPRINT, BuildConfig.APPLICATION_ID)
        private const val TAG = "WireGuard/Application"
        private lateinit var weakSelf: WeakReference<Application>

        fun get(): Application {
            return weakSelf.get()!!
        }

        suspend fun getBackend() = get().futureBackend.await()

        fun getRootShell() = get().rootShell

        fun getPreferencesDataStore() = get().preferencesDataStore

        fun getToolsInstaller() = get().toolsInstaller

        fun getTunnelManager() = get().tunnelManager

        fun getTurnProxyManager() = get().turnProxyManager

        fun getConnectionStateMachine() = get().connectionStateMachine

        fun getRoutingListManager() = get().routingListManager

        fun getSubscriptionManager() = get().subscriptionManager

        fun getSubscriptionStore() = get().subscriptionStore

        fun getCoroutineScope() = get().coroutineScope
    }

    init {
        weakSelf = WeakReference(this)
    }
}

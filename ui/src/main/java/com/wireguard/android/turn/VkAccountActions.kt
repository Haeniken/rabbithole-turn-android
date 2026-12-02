/* SPDX-License-Identifier: Apache-2.0 */
package com.wireguard.android.turn

import android.content.Context
import android.util.Log
import com.wireguard.android.Application
import com.wireguard.android.activity.VkAccountCoordinator
import com.wireguard.android.backend.Tunnel
import com.wireguard.android.backend.TurnBackend
import com.wireguard.android.util.applicationScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

internal object VkAccountActions {
    private val recovering = AtomicBoolean(false)

    suspend fun logout(context: Context) {
        VkAccountCoordinator.clearSession(context)
        val manager = Application.getTunnelManager()
        val pending = Application.getConnectionStateMachine().state.value.tunnelName
        for (tunnel in manager.getTunnels()) {
            if (tunnel.turnSettings?.enabled == true && (tunnel.state == Tunnel.State.UP || tunnel.name == pending)) {
                manager.setTunnelState(tunnel, Tunnel.State.DOWN)
            }
        }
        withContext(Dispatchers.IO) { TurnBackend.wgClearVKAccountPools() }
    }

    fun onSessionRejected(context: Context, generation: Long) {
        if (Application.getConnectionStateMachine().state.value.generation != generation) {
            return
        }
        if (!recovering.compareAndSet(false, true)) {
            return
        }
        applicationScope.launch {
            try {
                if (Application.getConnectionStateMachine().state.value.generation != generation) {
                    return@launch
                }
                val name = Application.getConnectionStateMachine().state.value.tunnelName
                Log.i("WireGuard/VkAccount", "VK session expired; stopping tunnel before sign-in")
                logout(context)
                val stoppedGeneration = Application.getConnectionStateMachine().state.value.generation
                val session = withContext(Dispatchers.IO) { VkAccountCoordinator.obtain(context) }
                if (session.isNotEmpty() && Application.getConnectionStateMachine().state.value.generation == stoppedGeneration && name != null) {
                    Application.getTunnelManager().getTunnels()[name]?.let {
                        Application.getTunnelManager().setTunnelState(it, Tunnel.State.UP)
                    }
                }
            } catch (_: Exception) {
                Log.w("WireGuard/VkAccount", "VK session recovery did not complete")
            } finally { recovering.set(false) }
        }
    }
}

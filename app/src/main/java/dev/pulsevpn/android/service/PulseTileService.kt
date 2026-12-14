package dev.pulsevpn.android.service

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import dev.pulsevpn.android.MainActivity
import dev.pulsevpn.android.PulseApp
import dev.pulsevpn.android.model.ConnectionState
import kotlinx.coroutines.launch

class PulseTileService : TileService() {

    companion object {
        fun requestTileUpdate(context: Context) {
            runCatching {
                requestListeningState(context, ComponentName(context, PulseTileService::class.java))
            }
        }
    }

    override fun onStartListening() {
        super.onStartListening()
        syncTile()
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    override fun onClick() {
        super.onClick()
        val app = application as PulseApp
        val ctrl = app.controller
        if (ctrl.isConnected()) {
            ctrl.disconnect()
            syncTile()
        } else {
            if (VpnService.prepare(this) != null) {
                val intent = Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    val pi = PendingIntent.getActivity(
                        this, 0, intent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                    startActivityAndCollapse(pi)
                } else {
                    @Suppress("DEPRECATION")
                    startActivityAndCollapse(intent)
                }
            } else {
                ctrl.scope.launch {
                    ctrl.connectAutopilot(null)
                    syncTile()
                }
            }
        }
    }

    private fun syncTile() {
        val tile = qsTile ?: return
        val st = (application as PulseApp).controller.status.value
        tile.state = when (st.state) {
            ConnectionState.CONNECTED -> Tile.STATE_ACTIVE
            ConnectionState.CONNECTING, ConnectionState.SCANNING, ConnectionState.RECONNECTING -> Tile.STATE_ACTIVE
            else -> Tile.STATE_INACTIVE
        }
        tile.label = "PulseVPN"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = when (st.state) {
                ConnectionState.CONNECTED -> st.activeNode?.name ?: "Подключено"
                ConnectionState.SCANNING -> "Подбор узла..."
                ConnectionState.CONNECTING -> "Подключение..."
                ConnectionState.RECONNECTING -> "Переподключение..."
                ConnectionState.ERROR -> "Ошибка (Kill Switch)"
                ConnectionState.DISCONNECTED -> "Отключено"
            }
        }
        tile.updateTile()
    }
}

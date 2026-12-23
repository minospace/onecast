package be.miro.onecast.playback

import android.content.ComponentName
import android.content.Context
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import be.miro.onecast.R
import be.miro.onecast.widget.WidgetState

/**
 * Quick Settings tile: plays or pauses the current episode. It shows the same snapshot as the
 * home-screen widget ([WidgetState]), so it's right even when [PlaybackService] isn't running. An
 * "active" tile (see the manifest): the system only asks for its state after [requestUpdate].
 */
@RequiresApi(Build.VERSION_CODES.N)
class PlaybackTileService : TileService() {

    override fun onStartListening() = render()

    override fun onClick() {
        val appContext = applicationContext
        val token = SessionToken(appContext, ComponentName(appContext, PlaybackService::class.java))
        val future = MediaController.Builder(appContext, token).buildAsync()
        future.addListener(
            {
                runCatching { future.get() }.getOrNull()?.let { if (it.isPlaying) it.pause() else it.play() }
                // The service pushes the new state itself, which comes back through requestUpdate.
                MediaController.releaseFuture(future)
            },
            ContextCompat.getMainExecutor(appContext),
        )
    }

    private fun render() {
        val tile = qsTile ?: return
        val state = WidgetState.read(this)
        val playing = state?.isPlaying == true
        tile.state = when {
            state == null -> Tile.STATE_UNAVAILABLE
            playing -> Tile.STATE_ACTIVE
            else -> Tile.STATE_INACTIVE
        }
        tile.icon = Icon.createWithResource(this, if (playing) R.drawable.ic_pause else R.drawable.ic_play)
        tile.label = getString(R.string.app_name)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = state?.title ?: getString(R.string.tile_nothing_to_play)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            tile.stateDescription = when {
                state == null -> getString(R.string.tile_nothing_to_play)
                playing -> getString(R.string.tile_playing)
                else -> getString(R.string.tile_paused)
            }
        }
        tile.updateTile()
    }

    companion object {
        /** Has the system re-read the tile. Harmless when the user hasn't added it. */
        fun requestUpdate(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
            runCatching {
                requestListeningState(context, ComponentName(context, PlaybackTileService::class.java))
            }
        }
    }
}

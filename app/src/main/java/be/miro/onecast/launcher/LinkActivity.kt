package be.miro.onecast.launcher

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import be.miro.onecast.ui.MainActivity
import be.miro.onecast.ui.player.PlayerActivity
import be.miro.onecast.ui.podcast.PodcastActivity

/**
 * Opens a screen from outside the app, with Home behind it: `onecast:player` or `onecast:podcast/<id>`.
 * It shows nothing itself, and only ever opens a screen, so any app may use it.
 */
class LinkActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val home = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val link = intent.data?.schemeSpecificPart.orEmpty()
        val podcastId = link.removePrefix("podcast/").takeIf { link.startsWith("podcast/") }?.toLongOrNull()
        val screen = when {
            podcastId != null -> PodcastActivity.intent(this, podcastId)
            link == "player" -> Intent(this, PlayerActivity::class.java)
            else -> null
        }
        startActivities(listOfNotNull(home, screen).toTypedArray())
        finish()
    }
}

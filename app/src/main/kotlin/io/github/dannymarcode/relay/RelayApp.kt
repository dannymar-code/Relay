package io.github.dannymarcode.relay

import android.app.Application
import android.content.Context
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.framework.CastOptions
import com.google.android.gms.cast.framework.OptionsProvider
import com.google.android.gms.cast.framework.SessionProvider
import com.google.android.gms.cast.framework.media.CastMediaOptions

class RelayApp : Application() {
    val player by lazy { Player(this).also { CastConnection(this, it).open() } }
}

val Context.player: Player get() = (applicationContext as RelayApp).player

/** Read by the Cast SDK, through the manifest. */
class CastOptionsProvider : OptionsProvider {
    override fun getCastOptions(context: Context): CastOptions = CastOptions.Builder()
        // Google's own player on the TV; every cast device has it and it needs no registration.
        .setReceiverApplicationId(CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID)
        .setStopReceiverApplicationWhenEndingSession(true)
        // Relay shows its own notification because it also has to keep the web server alive.
        .setCastMediaOptions(CastMediaOptions.Builder().setNotificationOptions(null).build())
        .build()

    override fun getAdditionalSessionProviders(context: Context): List<SessionProvider>? = null
}

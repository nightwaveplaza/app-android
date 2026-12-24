package one.plaza.nightwaveplaza

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import androidx.media3.common.util.UnstableApi
import one.plaza.nightwaveplaza.helpers.Keys

@UnstableApi
class ShortcutActionActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Trampoline avoids the system CLEAR_TASK flag destroying an already-open MainActivity
        if (intent?.action == Keys.ACTION_PLAY_RADIO) {
            startActivity(
                Intent(this, MainActivity::class.java)
                    .setAction(Keys.ACTION_PLAY_RADIO)
                    .addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP
                    )
            )
        }
        finish()
    }
}

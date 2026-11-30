package com.donnydey.openlounge

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer

/**
 * Round 6 (Donny t6339u, Nov 30 2026): tones the app plays itself.
 *  - Caller ringback: Open Lounge's marimba ringer (res/raw/ol_ring_facetime_style, the tone the phones ring with)
 *    (the generic ToneGenerator TONE_SUP_RINGTONE player was deleted), on the same stream decision (voice stream in
 *    communication mode, else media). Looping until accepted / declined / missed / cancelled / none / the cap.
 *  - Join chime: a posted unique link room (/r/abc-defg-hij) chimes when the other person joins (res/raw/ol_join_chime;
 *    not the marimba, not the message sounds). The page skips its copy when window.__olNativeJoinChime is set.
 */
object CallTones {
    private val SLUG = Regex("^[a-z]{3}-[a-z]{4}-[a-z]{3}$")
    @JvmStatic fun isPostRoom(id: String?): Boolean = id != null && SLUG.matches(id)

    /** AudioAttributes usage for the stream CallAudioPolicy.ringbackStream picked. Pure; unit-tested. */
    @JvmStatic fun usageFor(stream: Int): Int =
        if (stream == AudioManager.STREAM_VOICE_CALL) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_MEDIA

    /** Looping marimba player, or null (then the page plays the same marimba: its native-ringback watchdog). */
    @JvmStatic fun marimbaRingback(ctx: Context, stream: Int): MediaPlayer? = player(ctx, R.raw.ol_ring_facetime_style, usageFor(stream), loop = true)

    /** window event for the page's verified native-ringback watchdog. Pure; unit-tested. */
    @JvmStatic fun ringbackEventJs(playing: Boolean): String =
        "(function(){try{window.dispatchEvent(new CustomEvent('openlounge:native-ringback',{detail:{playing:$playing}}))}catch(e){}})();"

    private var chime: MediaPlayer? = null
    @JvmStatic fun playJoinChime(ctx: Context) {
        try { chime?.release() } catch (_: RuntimeException) {}
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val inComm = am?.mode == AudioManager.MODE_IN_COMMUNICATION
        chime = player(ctx, R.raw.ol_join_chime, if (inComm) AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING else AudioAttributes.USAGE_NOTIFICATION_EVENT, loop = false)
        chime?.setOnCompletionListener { p -> try { p.release() } catch (_: RuntimeException) {}; if (chime === p) chime = null }
    }

    private fun player(ctx: Context, res: Int, usage: Int, loop: Boolean): MediaPlayer? {
        val mp = MediaPlayer()
        return try {
            ctx.resources.openRawResourceFd(res).use { fd -> mp.setDataSource(fd.fileDescriptor, fd.startOffset, fd.length) }
            mp.setAudioAttributes(AudioAttributes.Builder().setUsage(usage).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
            mp.isLooping = loop
            mp.setVolume(1f, 1f)
            mp.prepare()
            mp.start()
            mp
        } catch (e: Exception) {
            try { mp.release() } catch (_: RuntimeException) {}
            null
        }
    }
}

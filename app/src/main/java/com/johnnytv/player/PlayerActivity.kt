package com.johnnytv.player

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.OnBackPressedCallback
import androidx.media3.common.AudioAttributes
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.hls.playlist.DefaultHlsPlaylistTracker
import androidx.lifecycle.lifecycleScope
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import android.os.Looper
import android.os.Handler
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil

@OptIn(UnstableApi::class)
class PlayerActivity : AppCompatActivity() {

    private lateinit var prefs: Prefs
    private lateinit var playerView: PlayerView
    private lateinit var statusLabel: TextView
    private lateinit var nowPlayingLabel: TextView
    private lateinit var loadingView: View

    /**
     * One client for the life of the screen. Building a fresh one per channel
     * change would throw away the connection pool every time the viewer pressed
     * down, which is the opposite of what channel surfing needs.
     */
    private val client: XtreamClient by lazy { prefs.client() }

    private var player: ExoPlayer? = null
    private var urls: List<String> = emptyList()
    private var urlIndex = 0
    private var title: String = ""
    private var kind: Kind = Kind.LIVE
    private var contentId: String = ""

    /** The channels either side of this one, so up and down change channel. */
    private var siblings: List<StreamItem> = emptyList()

    /** The "put this on?" question, while it is up. Only ever one at a time. */
    private var castAsk: AlertDialog? = null
    private lateinit var channelLabel: TextView

    /** Where a held-down button has walked to, before it settles and tunes. */
    private var pendingIndex = -1

    /** The recording being watched while it is still being written. */
    private var pendingRecordingId = ""

    /** This channel has stalled on this line before, so hold more in hand. */
    private var deeperBuffer = false

    /**
     * The live channel's own connection, kept by the app rather than by the
     * player - see the note where it is made.
     */
    private var steadyFeed: LineFeed? = null

    /** What the line had done when last looked at, so only changes are written down. */
    private var lineConnects = 0
    private var lineJoins = 0
    private var lineGaps = 0
    private var lineClocks = 0
    private var lineRepeats = 0

    /*
     * HOW LONG A CHANNEL TAKES TO START, MEASURED.
     *
     * Switched on from config.json while the new feed is being judged. Each
     * channel opened takes it in turn to start the new way and the old way,
     * and says on screen how long it took and how many goes it needed - so
     * the two can be compared on the same box, the same line and the same
     * evening rather than from memory.
     */
    private var tuneStartedAt = 0L
    private var tuneAttempts = 0
    private var tuneTimed = false
    private var steadyThisTune = true
    private val steadyLine = LineShare()

    /** A recording being played back: a list of chunk files, not a live stream. */
    private var playlist = false

    /** Recordings go to the television's own decoder first once software has failed on this box. */
    private var hardwareFirst = false

    /** Where this recording is served from, so a switch of decoder is remembered for that place only. */
    private var recordingSource = ""

    /** Frames the decoder was too slow to show, and when the current run of them began. */
    private var droppedTotal = 0
    private var droppedRun = 0
    private var droppedRunStartedAt = 0L

    /** When the picture last stopped moving, so a stall can be caught early. */
    private var stalledSince = 0L

    /**
     * WHERE THE PICTURE HAD GOT TO A SECOND AGO.
     *
     * The player's own state is not to be trusted for this. A feed that has gone
     * quiet without closing leaves ExoPlayer sitting in READY, believing it is
     * playing, for as long as the socket stays open - which is precisely the
     * frozen picture everybody recognises and the reason the only cure used to be
     * changing channel and changing back. The clock, on the other hand, cannot
     * lie: if the position has not moved, nothing is being played, whatever the
     * player says about it.
     */
    private var lastPosition = -1L
    private var lastMoved = 0L

    private var resumeFrom: Long = 0L
    private var hasSeeked = false
    private var retriesOnCurrentUrl = 0
    private var playedCurrentUrl = false
    private var pendingRetry: Runnable? = null
    private var guideJob: kotlinx.coroutines.Job? = null

    /**
     * Whether the player's own controls are on screen. Read from the view instead
     * and the answer is "no" while they are still sliding into place, which is
     * exactly when someone pressing OK then down would lose the press.
     */
    private var controlsUp = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        setContentView(R.layout.activity_player)

        playerView = findViewById(R.id.playerView)
        statusLabel = findViewById(R.id.playerStatus)
        nowPlayingLabel = findViewById(R.id.playerNowPlaying)
        channelLabel = findViewById(R.id.playerChannel)
        loadingView = findViewById(R.id.playerLoading)

        urls = intent.getStringArrayListExtra(EXTRA_URLS) ?: emptyList()
        playlist = intent.getBooleanExtra(EXTRA_PLAYLIST, false)
        recordingSource = recordingSourceOf(urls.firstOrNull())
        /*
         * WHICH DECODER A RECORDING STARTS ON.
         *
         * The forgiving decoder is the right first choice on a Shield playing
         * its own much-rejoined recordings. It is the wrong one in three
         * cases, and in each the television's own decoder goes first:
         * software has already given up on this box; the box is a light one
         * (a Google TV or a Firestick), which cannot decode full 1080p in
         * software at all; or recordings from this same place have already
         * been seen to drop frames here.
         */
        hardwareFirst = prefs.softwareDecoderFailed ||
            (playlist && BoxMemory.isLight(this)) ||
            (playlist && prefs.recordingDroppedFrames(recordingSource))
        title = intent.getStringExtra(EXTRA_TITLE) ?: ""
        contentId = intent.getStringExtra(EXTRA_CONTENT_ID) ?: ""
        kind = runCatching { Kind.valueOf(intent.getStringExtra(EXTRA_KIND) ?: Kind.LIVE.name) }
            .getOrDefault(Kind.LIVE)
        landedOn = ""

        if (urls.isEmpty()) {
            showStatus(getString(R.string.nothing_to_play))
            return
        }

        // ONE CONNECTION, AND A RECORDING ALREADY HOLDING IT.
        //
        // Opening a live stream now means two connections on a line that allows
        // one: the portal drops one of them, and what the viewer actually sees
        // is endless buffering or "could not play" while their recording quietly
        // suffers. Neither is a thing anybody can diagnose from the sofa.
        //
        // So it is handled instead of risked. The channel being recorded is
        // played from the file being written - a few seconds behind live, no
        // second connection, and the recording is untouched. Any other channel
        // says plainly why it cannot open.
        if (kind == Kind.LIVE && RecorderService.isRecording) {
            val recording = RecordingStore.all(this).firstOrNull { it.isRecording }
            if (recording != null && recording.streamId == contentId) {
                val parts = recording.files(this).map { android.net.Uri.fromFile(it).toString() }
                if (parts.isNotEmpty()) {
                    urls = parts
                    playlist = true
                    kind = Kind.VOD
                    recordingSource = "this box"
                    hardwareFirst = hardwareFirst || BoxMemory.isLight(this) ||
                        prefs.recordingDroppedFrames(recordingSource)
                    title = recording.title
                    nowPlayingLabel.text = getString(R.string.record_watching_recording)
                    nowPlayingLabel.visibility = View.VISIBLE
                    nowPlayingLabel.removeCallbacks(hideNowPlaying)
                    nowPlayingLabel.postDelayed(hideNowPlaying, 8_000L)
                }
            } else {
                showStatus(getString(R.string.record_busy_watching))
                urls = emptyList()
                return
            }
        }

        resumeFrom = if (kind == Kind.LIVE) 0L else prefs.position(kind, contentId)

        if (kind == Kind.LIVE) {
            // Prefer the list exactly as it was on screen - same order, same
            // search filter - so "next channel" means the next one the viewer
            // could see. Only fall back to the whole category if that list has
            // been rebuilt since.
            val queue = Catalog.playbackQueue
            siblings = if (queue.any { it.streamId == contentId }) {
                queue
            } else {
                val category = intent.getStringExtra(EXTRA_CATEGORY).orEmpty()
                if (category.isNotBlank() && Catalog.isLoaded) {
                    Catalog.liveChannels(category, prefs.favouriteIds(Kind.LIVE))
                } else {
                    emptyList()
                }
            }
        }
        if (kind == Kind.LIVE && contentId.isNotBlank()) showNowPlaying()

        playerView.keepScreenOn = true
        playerView.setShowNextButton(false)
        playerView.setShowPreviousButton(false)
        playerView.setControllerShowTimeoutMs(4000)
        playerView.setControllerAutoShow(false)
        if (kind == Kind.LIVE) {
            // Nothing to skip through on a live feed - the seek arrows just
            // sit either side of the spinner looking like leftovers.
            playerView.setShowRewindButton(false)
            playerView.setShowFastForwardButton(false)
        }
        playerView.setControllerVisibilityListener(
            PlayerView.ControllerVisibilityListener { visibility ->
                controlsUp = visibility == View.VISIBLE
            }
        )

        // With the controls open, back should put them away rather than walking
        // out of the channel.
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (controlsUp) {
                    playerView.hideController()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                    isEnabled = true
                }
            }
        })
    }

    override fun onStart() {
        super.onStart()
        if (urls.isNotEmpty()) startPlayback()
        if (kind == Kind.LIVE) playerView.post(castWatch)
        if (kind == Kind.LIVE && !playlist) playerView.postDelayed(stallWatch, STALL_CHECK_MS)
        playerView.postDelayed(teamWatch, TEAM_CHECK_MS)
        if (kind == Kind.LIVE && !playlist) playerView.postDelayed(recordingWatch, RECORDING_CHECK_MS)
        if (kind != Kind.LIVE) playerView.postDelayed(positionWatch, POSITION_SAVE_MS)
    }

    override fun onStop() {
        super.onStop()
        playerView.removeCallbacks(positionWatch)
        rememberPosition()
        cancelPendingRetry()
        // The picture watchdog has nothing to watch once the screen has gone.
        handler.removeCallbacks(freezeWatch)
        playerView.removeCallbacks(applyChannelStep)
        pendingIndex = -1
        // A banner naming a channel we never tuned to would still be sitting
        // there when the screen came back.
        channelLabel.removeCallbacks(hideChannelLabel)
        channelLabel.visibility = View.GONE
        playerView.removeCallbacks(castWatch)
        playerView.removeCallbacks(stallWatch)
        playerView.removeCallbacks(teamWatch)
        playerView.removeCallbacks(waitForChunk)
        playerView.removeCallbacks(recordingWatch)
        resetStallClock()
        castAsk?.dismiss()
        castAsk = null
        releasePlayer()
        tuneStartedAt = 0L
    }

    /*
     * THE PLACE IN A FILM, KEPT WHILE IT PLAYS.
     *
     * The place used to be written down once, as this screen closed. That is
     * the one moment a great many boxes never reach: a stick powered from the
     * back of the television loses its power the instant the set is switched
     * off, and a box short of memory is simply stopped. Either way the film
     * started from the beginning the next evening, and it looked as though
     * the app had forgotten.
     *
     * So it is written down every half minute while the picture is moving.
     * The most that can now be lost is half a minute.
     */
    private val positionWatch = object : Runnable {
        override fun run() {
            if (player?.isPlaying == true) rememberPosition()
            playerView.postDelayed(this, POSITION_SAVE_MS)
        }
    }

    private fun rememberPosition() {
        val active = player ?: return
        if (kind == Kind.LIVE || contentId.isBlank()) return
        // Catch-up is gone from the portal in a few days; a place kept in it
        // would sit in Continue Watching pointing at nothing.
        if (contentId.startsWith(CatchUpActivity.CONTENT_PREFIX)) return
        val position = active.currentPosition
        val duration = if (active.duration > 0) active.duration else 0L
        prefs.savePosition(kind, contentId, position, duration, listed = kind != Kind.SERIES)
    }

    // ---------- changing channel from the phone ----------

    /**
     * Two jobs on one timer.
     *
     * It tells the website what is on this screen, which is what lets the site
     * say "your TV is on TSN" rather than handing somebody a dead picture on a
     * one-connection line. And it looks for a channel the phone has asked for,
     * because wanting to change what the television is showing is the whole
     * point - waiting for somebody to back out to the home screen first would
     * defeat it.
     */
    private val castWatch = object : Runnable {
        override fun run() {
            lifecycleScope.launch {
                val command = withContext(Dispatchers.IO) {
                    if (contentId.isNotBlank()) CastLink.report(prefs, contentId, title)
                    CastLink.peek(prefs)
                }
                if (command != null && !isFinishing) obeyCast(command)
            }
            playerView.postDelayed(this, CAST_POLL_MS)
        }
    }

    /**
     * Asks before taking the screen off whoever is sitting in front of it.
     *
     * A phone can be anywhere. This television is in somebody's living room,
     * and there may well be a person watching it who did not send anything. So
     * a request that arrives while something is playing is an offer, not an
     * order: whoever is holding the remote decides, and ignoring it is the
     * answer if nobody is there. The phone gets its way instantly only when the
     * app is idle on the home screen, where there is nothing to interrupt.
     */
    private fun obeyCast(command: CastLink.Command) {
        // Cleared whatever happens - including when the answer is no. A request
        // that survived being declined would simply ask again five seconds later.
        lifecycleScope.launch { withContext(Dispatchers.IO) { CastLink.ack(prefs) } }
        if (command.id == contentId) return
        val channel = Catalog.live.firstOrNull { it.streamId == command.id } ?: return
        if (castAsk != null) return

        val dialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.cast_ask_title))
            .setMessage(getString(R.string.cast_ask_message, channel.name))
            .setPositiveButton(R.string.cast_ask_yes) { _, _ ->
                playerView.removeCallbacks(applyChannelStep)
                pendingIndex = -1
                tune(channel)
            }
            .setNegativeButton(R.string.cast_ask_no, null)
            .create()
        dialog.setOnDismissListener { castAsk = null }
        castAsk = dialog
        dialog.show()
        // An empty room should not be left holding a question for ever.
        playerView.postDelayed({ if (dialog.isShowing) dialog.dismiss() }, CAST_ASK_MS)
    }

    // ---------- changing channel from the remote ----------

    /**
     * Up and down change channel while a live stream is playing, in the order the
     * list you came from was showing. Handled here rather than by the player's own
     * controls, which would otherwise take the press for seeking.
     */
    /** For the picture watchdog below; nothing else needs one. */
    private val handler = Handler(Looper.getMainLooper())

    /** How many of the recording's parts the player has been handed so far. */
    private var queued = 0

    /**
     * WATCHING A RECORDING WHILE IT IS STILL BEING MADE.
     *
     * True when the thing on screen is the playlist of a recording the
     * recorder is still writing. The player is then following a growing
     * file rather than playing a finished one, and three things change:
     * it starts at the beginning rather than at the live edge, it is never
     * hurried to catch up, and a hiccup reading the playlist restarts it
     * where it was rather than ending the show.
     */
    private val chasing: Boolean
        get() = playlist && contentId.startsWith("rec:") &&
            urls.size == 1 && urls[0].endsWith(".m3u8") &&
            RecorderService.isRecording &&
            RecorderService.activeId == contentId.removePrefix("rec:")

    private var chaseRestarts = 0
    private var chaseFactory: DataSource.Factory? = null

    /**
     * The growing playlist as a source the player will follow patiently.
     *
     * Two settings differ from the player's own defaults for live playlists.
     * The player gives up on a playlist that has not changed for three and a
     * half parts - fair for a broadcaster, wrong for a recorder waiting out a
     * dropped feed - so that limit is lifted. And a live playlist is normally
     * played a touch fast or slow to settle at a set distance behind the
     * edge; this one is watched from wherever the viewer is, at normal speed.
     */
    private fun chaseSource(factory: DataSource.Factory, url: String): HlsMediaSource {
        val item = MediaItem.Builder()
            .setUri(url)
            .setLiveConfiguration(
                MediaItem.LiveConfiguration.Builder()
                    .setMinPlaybackSpeed(1f)
                    .setMaxPlaybackSpeed(1f)
                    .build()
            )
            .build()
        return HlsMediaSource.Factory(factory)
            .setPlaylistTrackerFactory { dataSourceFactory, policy, parserFactory ->
                DefaultHlsPlaylistTracker(dataSourceFactory, policy, parserFactory, 1_000_000.0)
            }
            .createMediaSource(item)
    }

    /** Opens the growing playlist again at the position it was at. */
    private fun restartChase(exo: ExoPlayer, at: Long) {
        val factory = chaseFactory ?: return
        chaseRestarts++
        PlaybackLog.add(this, "reopening the recording at " + at + "ms (" + chaseRestarts + ")")
        exo.setMediaSource(chaseSource(factory, urls[0]))
        exo.seekTo(at.coerceAtLeast(0L))
        exo.prepare()
        exo.playWhenReady = true
    }

    /*
     * WATCHING FOR A FROZEN PICTURE.
     *
     * Sound playing over a still image is the one failure nobody notices until
     * they turn round. The player is not stuck - it is happily decoding audio -
     * so nothing reports an error and nothing recovers.
     *
     * The count of frames the decoder has actually put on screen is checked
     * against the clock: if the recording is advancing and no new frame has
     * appeared for several seconds, the picture is frozen. A short seek makes
     * the decoder start again from a fresh point, which is what a person does
     * by hand when they nudge the remote - and what fixed it tonight.
     */
    private var lastFrames = -1L
    private var lastFrameCheck = 0L
    private var freezeNudges = 0
    private val freezeWatch = Runnable { checkForFrozenPicture() }

    /**
     * Hands over the next slice of a long recording.
     *
     * Called when the player is built and again as it works through what it
     * has, so there is always more queued ahead of it but never the lot.
     */
    private fun addNextBatch(exo: ExoPlayer) {
        if (queued >= urls.size) return
        val until = minOf(queued + BATCH, urls.size)
        val slice = urls.subList(queued, until).map { MediaItem.fromUri(it) }
        if (queued == 0) exo.setMediaItems(slice) else exo.addMediaItems(slice)
        queued = until
    }

    private fun checkForFrozenPicture() {
        val exo = player ?: return
        handler.postDelayed(freezeWatch, 3_000L)
        if (!exo.isPlaying) return

        val frames = runCatching { exo.videoDecoderCounters?.renderedOutputBufferCount?.toLong() }
            .getOrNull() ?: return
        val position = exo.currentPosition

        if (lastFrames >= 0 && frames == lastFrames && position > lastFrameCheck + 2_000L) {
            // Sound moving, pictures not: nudge the decoder into life again.
            if (freezeNudges < 20) {
                freezeNudges++
                PlaybackLog.add(this, "picture frozen at " + position + "ms - nudging (" + freezeNudges + ")")
                exo.seekTo(position + 200L)
            }
        }
        lastFrames = frames
        lastFrameCheck = position
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // The record button on a remote that has one. Nothing else on this
        // screen wants it, so it can be taken straight.
        if (event.action == KeyEvent.ACTION_DOWN &&
            event.keyCode == KeyEvent.KEYCODE_MEDIA_RECORD &&
            kind == Kind.LIVE
        ) {
            val channel = Catalog.live.firstOrNull { it.streamId == contentId }
            if (channel != null) RecordDialog.showForLive(this, channel)
            return true
        }
        // The picture is frozen and the viewer got there before the watchdog did.
        // One press puts the channel back on rather than making them walk up the
        // list and back down again.
        if (event.action == KeyEvent.ACTION_DOWN && kind == Kind.LIVE && !playlist &&
            (event.keyCode == KeyEvent.KEYCODE_MENU ||
                event.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
        ) {
            android.widget.Toast.makeText(this, R.string.refreshing_picture, android.widget.Toast.LENGTH_SHORT).show()
            liveLog("viewer pressed refresh")
            retune()
            return true
        }

        // HOLD SELECT: a second screen, or a recording, without leaving the
        // channel. A short press still brings the player's controls up exactly
        // as before - it is just decided on the way up, once it is known the
        // button was not being held.
        val isSelect = event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
            event.keyCode == KeyEvent.KEYCODE_ENTER ||
            event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
        if (isSelect && kind == Kind.LIVE && !playlist &&
            (holdingSelect || (!controlsUp && !playerView.isControllerFullyVisible))
        ) {
            when (event.action) {
                KeyEvent.ACTION_DOWN -> {
                    if (event.repeatCount == 0) {
                        holdingSelect = true
                        selectHandled = false
                    } else if (holdingSelect && !selectHandled &&
                        (event.isLongPress || event.repeatCount >= 8)
                    ) {
                        selectHandled = true
                        holdingSelect = false
                        showHoldMenu()
                    }
                    return true
                }
                KeyEvent.ACTION_UP -> {
                    val wasHolding = holdingSelect
                    holdingSelect = false
                    if (wasHolding && !selectHandled) playerView.showController()
                    return true
                }
            }
        }

        val step = stepFor(event.keyCode)
        // Only while the player's own controls are hidden. With them showing, the
        // remote belongs to them - that is how you reach the subtitles button.
        if (step != 0 && kind == Kind.LIVE && siblings.size > 1 &&
            !controlsUp && !playerView.isControllerFullyVisible
        ) {
            when (event.action) {
                KeyEvent.ACTION_DOWN -> {
                    queueChannelStep(step)
                    return true
                }
                // The release has to be swallowed as well. Left to reach the
                // player, it opens the controls over every channel change.
                KeyEvent.ACTION_UP -> return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    /** Says when a followed team's game is about to start, whatever is on. */
    private val teamWatch = object : Runnable {
        override fun run() {
            checkTeamReminder(if (kind == Kind.LIVE) contentId else "")
            playerView.postDelayed(this, TEAM_CHECK_MS)
        }
    }

    private var holdingSelect = false
    private var selectHandled = false

    /** What holding select offers while a channel is on. */
    private fun showHoldMenu() {
        val channel = Catalog.live.firstOrNull { it.streamId == contentId }
        val options = listOf(getString(R.string.player_add_screen), getString(R.string.record_this))
        showOptions(title.ifBlank { channel?.name.orEmpty() }, options) { which ->
            when (which) {
                0 -> {
                    if (RecorderService.isRecording) {
                        android.widget.Toast.makeText(
                            this, R.string.multiview_recording, android.widget.Toast.LENGTH_LONG
                        ).show()
                    } else {
                        // This screen lets go of the line as it closes, and the
                        // two screens then share it between them.
                        MultiViewActivity.open(this, contentId)
                        finish()
                    }
                }
                1 -> if (channel != null) RecordDialog.showForLive(this, channel)
            }
        }
    }

    private fun stepFor(keyCode: Int): Int = when (keyCode) {
        KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN,
        KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_MEDIA_NEXT -> 1

        KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP,
        KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> -1

        else -> 0
    }

    /**
     * Walks the list and shows where the presses have got to, but waits for the
     * viewer to stop pressing before tuning. Holding the button down repeats at
     * about twenty presses a second; opening twenty streams would knock a
     * single-connection line over before the first one had a picture.
     */
    private fun queueChannelStep(by: Int) {
        if (siblings.isEmpty()) return
        val here = if (pendingIndex >= 0) {
            pendingIndex
        } else {
            siblings.indexOfFirst { it.streamId == contentId }.coerceAtLeast(0)
        }
        pendingIndex = ((here + by) % siblings.size + siblings.size) % siblings.size
        showChannelLabel(siblings[pendingIndex])
        playerView.removeCallbacks(applyChannelStep)
        playerView.postDelayed(applyChannelStep, CHANNEL_SETTLE_MS)
    }

    private val applyChannelStep = Runnable {
        val index = pendingIndex
        pendingIndex = -1
        val next = siblings.getOrNull(index)
        if (next != null && next.streamId != contentId && !isFinishing) tune(next)
    }

    /** Switches to [next] and starts it playing. */
    private fun tune(next: StreamItem) {
        // Same rule as every other way into a channel, applied here too
        // because surfing with up and down never leaves this screen.
        if (RecorderService.isRecording && RecorderService.activeStreamId != next.streamId) {
            android.widget.Toast.makeText(this, R.string.record_busy_watching, android.widget.Toast.LENGTH_LONG).show()
            return
        }
        // Anything still pending belongs to the channel we are leaving.
        cancelPendingRetry()
        guideJob?.cancel()
        nowPlayingLabel.removeCallbacks(hideNowPlaying)
        nowPlayingLabel.visibility = View.GONE

        contentId = next.streamId
        title = next.name
        landedOn = next.streamId
        urls = client.liveUrls(next.streamId)
        urlIndex = 0
        retriesOnCurrentUrl = 0
        playedCurrentUrl = false
        tuneStartedAt = 0L

        showChannelLabel(next)
        playerView.hideController()
        startPlayback()
        showNowPlaying()
    }

    private fun showChannelLabel(channel: StreamItem) {
        channelLabel.text =
            if (channel.num.isBlank()) channel.name else "${channel.num}  ·  ${channel.name}"
        channelLabel.visibility = View.VISIBLE
        channelLabel.removeCallbacks(hideChannelLabel)
        channelLabel.postDelayed(hideChannelLabel, 4_000L)
    }

    private val hideChannelLabel = Runnable { channelLabel.visibility = View.GONE }
    private val hideNowPlaying = Runnable { nowPlayingLabel.visibility = View.GONE }

    /**
     * Sitting at the live edge of a recording in progress.
     *
     * Checks every few seconds for a chunk that has finished since, and picks up
     * from there. The status line says what is happening, because a still
     * picture with no explanation reads as broken.
     */
    private fun waitForMoreRecording() {
        val recordingId = contentId.removePrefix("rec:")
        showStatus(getString(R.string.recording_catching_up))
        playerView.removeCallbacks(waitForChunk)
        playerView.postDelayed(waitForChunk, CHUNK_WAIT_MS)
        pendingRecordingId = recordingId
    }

    // The type is written out because this reschedules itself, and without it
    // the compiler is working out the type of a thing from a body that mentions
    // that same thing.
    private val waitForChunk: Runnable = Runnable {
        val id = pendingRecordingId
        if (id.isBlank() || isFinishing) return@Runnable
        val recording = RecordingStore.find(this, id)
        val files = recording?.playableFiles(this).orEmpty()
        if (files.size > urls.size) {
            // Something new has finished being written. Continue from it.
            val fresh = files.drop(urls.size).map { android.net.Uri.fromFile(it).toString() }
            urls = urls + fresh
            hideStatus()
            val active = player
            if (active != null) {
                for (url in fresh) active.addMediaItem(MediaItem.fromUri(url))
                active.prepare()
                active.playWhenReady = true
            } else {
                startPlayback()
            }
        } else if (recording?.isRecording == true) {
            playerView.postDelayed(waitForChunk, CHUNK_WAIT_MS)
        } else {
            // The recording has finished and there is nothing more coming.
            finish()
        }
    }

    /**
     * A RECORDING STARTING UNDERNEATH THE PICTURE.
     *
     * Opening a channel while something records is already refused. What was
     * missing is the other order of events: watching a channel, then starting a
     * recording from the very screen you are watching on. Both then want the
     * line's one connection, the portal picks one, and the viewer is told their
     * channel is offline - which it is not.
     *
     * So the player gets out of the way. On the channel being recorded it
     * switches to playing the recording, which costs no connection at all and
     * is a few seconds behind live. On any other channel it says why and stops.
     */
    private val recordingWatch = object : Runnable {
        override fun run() {
            if (isFinishing) return
            if (kind == Kind.LIVE && !playlist && RecorderService.isRecording) {
                val recording = RecordingStore.all(this@PlayerActivity)
                    .firstOrNull { it.isRecording }
                val sameChannel = RecorderService.activeStreamId == contentId
                val fromDisk = recording?.playlistFile(this@PlayerActivity)
                if (sameChannel && fromDisk != null) {
                    android.widget.Toast.makeText(
                        this@PlayerActivity,
                        R.string.record_watching_recording,
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                    startPlaylist(
                        this@PlayerActivity,
                        urls = listOf(android.net.Uri.fromFile(fromDisk).toString()),
                        title = title,
                        contentId = "rec:" + recording.id
                    )
                    finish()
                    return
                }
                if (!sameChannel) {
                    android.widget.Toast.makeText(
                        this@PlayerActivity,
                        R.string.record_busy_watching,
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                    finish()
                    return
                }
            }
            playerView.postDelayed(this, RECORDING_CHECK_MS)
        }
    }

    // ---------- fixing itself ----------

    /**
     * THE STALL WATCHDOG.
     *
     * ExoPlayer reports an error when a stream breaks, and reconnecting from
     * that is old behaviour. What it does not report is the far commoner
     * failure: the portal keeps the socket open and simply stops sending. The
     * player sits in BUFFERING for ever, perfectly happy, showing a spinner,
     * and nothing in the code below ever fires.
     *
     * So the picture is watched rather than the player. Three seconds of
     * nothing moving is not a wobble, it is a feed that has gone away, and the
     * cure is the one that already exists - throw the connection away and open
     * it again. A viewer who would have sat looking at a spinner gets a couple
     * of seconds of frozen picture instead.
     *
     * Twice on the same channel and it is not luck: that channel is noted, and
     * from then on it starts with a much deeper buffer on this line.
     */
    /**
     * WHAT THE LINE DID, WRITTEN DOWN.
     *
     * The log said when the spinner came and went but nothing about the
     * connection underneath, which is where a repeat or a jump comes from. Now
     * every time the line is reopened it says so, and says how the two ends
     * were joined: at the exact packet, at the next whole picture, or by the
     * time of day because the server came back counting from a different
     * clock. "It jumped back ten seconds" can be read off the television as
     * one of those three.
     */
    private fun noteLine(exo: ExoPlayer) {
        val feed = steadyFeed ?: return
        val connects = feed.connects
        val joins = feed.joins
        val gaps = feed.gaps
        val clocks = feed.clockChanges
        val repeats = feed.repeats
        if (connects == lineConnects && joins == lineJoins && gaps == lineGaps && clocks == lineClocks &&
            repeats == lineRepeats
        ) return
        val ahead = ((exo.bufferedPosition - exo.currentPosition).coerceAtLeast(0L) / 100L) / 10.0
        if (connects > lineConnects && connects > 1) {
            liveLog(
                "line reopened (connection " + connects + "), " + ahead + "s in hand" +
                    (if (feed.lastError.isNotBlank()) " - " + feed.lastError else "")
            )
        }
        if (clocks > lineClocks) liveLog("server came back on a different clock - carried on by the time of day, " + ahead + "s in hand")
        if (joins > lineJoins) liveLog("joined at the exact packet - nothing repeated, nothing missed")
        if (gaps > lineGaps) liveLog("no exact join - carried on at the next whole picture")
        if (repeats > lineRepeats) liveLog("server sent a stretch a second time without hanging up - dropped the repeat, " + ahead + "s in hand")
        lineConnects = connects
        lineJoins = joins
        lineGaps = gaps
        lineClocks = clocks
        lineRepeats = repeats
    }

    private val stallWatch = object : Runnable {
        override fun run() {
            val active = player
            if (active != null && !isFinishing) {
                noteLine(active)
                val state = active.playbackState
                val wanted = active.playWhenReady &&
                    state != Player.STATE_IDLE && state != Player.STATE_ENDED
                if (!wanted) {
                    // Paused on purpose, or finished. Nothing to rescue.
                    resetStallClock()
                } else {
                    val now = System.currentTimeMillis()
                    val at = active.currentPosition
                    if (at != lastPosition) {
                        // Moving. Whatever happened before does not count.
                        lastPosition = at
                        lastMoved = now
                        stalledSince = 0L
                    } else {
                        if (lastMoved == 0L) lastMoved = now
                        val still = now - lastMoved
                        // A spinner is honest about being stuck, so it gets less
                        // rope than a picture that is frozen while claiming to
                        // play - that one is given a few seconds in case the feed
                        // is only catching its breath.
                        val patience = if (state == Player.STATE_BUFFERING) STALL_MS else FROZEN_MS
                        if (still >= patience) {
                            resetStallClock()
                            liveLog(
                                (if (state == Player.STATE_BUFFERING) "spinner" else "frozen picture") +
                                    " for " + (still / 1000L) + "s - reconnecting"
                            )
                            if (prefs.noteStall(contentId)) deeperBuffer = true
                            // Exactly what changing channel and changing back
                            // does, minus the viewer having to think of it.
                            retune()
                        }
                    }
                }
            }
            playerView.postDelayed(this, STALL_CHECK_MS)
        }
    }

    private fun resetStallClock() {
        stalledSince = 0L
        lastPosition = -1L
        lastMoved = 0L
    }

    /**
     * OFF AND ON AGAIN, PROPERLY.
     *
     * The old connection is dropped and the same channel opened from scratch: a
     * new socket, a new buffer, nothing carried over from the feed that died.
     * It is the one move that has always worked, so the app does it itself the
     * moment the picture stops moving, and the viewer can ask for it by hand
     * with the menu button when they get there first.
     */
    private fun retune() {
        cancelPendingRetry()
        resetStallClock()
        retriesOnCurrentUrl = 0
        playedCurrentUrl = false
        showLoading()
        playerView.post { if (!isFinishing) startPlayback() }
    }

    // ---------- playback ----------

    private fun startPlayback() {
        releasePlayer()
        // A fresh stream starts the clock again, so the last one's silence is not
        // counted against it.
        resetStallClock()
        if (tuneStartedAt == 0L) {
            tuneStartedAt = android.os.SystemClock.elapsedRealtime()
            tuneAttempts = 0
            tuneTimed = false
            steadyThisTune = !prefs.startTiming || prefs.nextTimingTurn()
        }
        tuneAttempts++
        if (kind == Kind.LIVE && !playlist && urlIndex < urls.size) {
            if (tuneAttempts == 1) PlaybackLog.start(this, "live: " + title)
            liveLog(
                "opening " + (if (urls[urlIndex].contains(".m3u8")) "playlist form" else "raw feed") +
                    ", try " + tuneAttempts +
                    (if (deeperBuffer || prefs.isJumpy(contentId)) ", deep buffer" else "")
            )
        }
        if (urlIndex >= urls.size) {
            showStatus(getString(R.string.could_not_play, title))
            return
        }

        val httpFactory = DefaultHttpDataSource.Factory()
            .setUserAgent(Config.USER_AGENT)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(20_000)

        // IPTV portals are less steady than a commercial video service, so hold a
        // deeper buffer than the ExoPlayer defaults: start playing quickly, then keep
        // up to a minute in hand to ride out a wobbly feed.
        // A channel that has stalled here before starts with a cushion instead
        // of the usual quick start: a second and a half of extra wait once beats
        // a freeze every few minutes.
        val jumpy = deeperBuffer || prefs.isJumpy(contentId)
        // A film or an episode loads well ahead; see Config.
        val film = kind != Kind.LIVE && !playlist
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                if (film) Config.VOD_MIN_BUFFER_MS
                else if (jumpy) Config.MIN_BUFFER_MS * 2 else Config.MIN_BUFFER_MS,
                if (film) Config.VOD_MAX_BUFFER_MS else Config.MAX_BUFFER_MS,
                if (jumpy) Config.BUFFER_FOR_PLAYBACK_DEEP_MS else Config.BUFFER_FOR_PLAYBACK_MS,
                if (jumpy) Config.BUFFER_AFTER_REBUFFER_MS * 2 else Config.BUFFER_AFTER_REBUFFER_MS
            )
            .setBackBuffer(30_000, true)
            .apply { if (film) setTargetBufferBytes(Config.VOD_BUFFER_BYTES) }
            // Start on a duration of video rather than a number of bytes, so a
            // high-bitrate channel doesn't sit there filling a byte quota first.
            // A film goes by size instead, so loading far ahead cannot outgrow
            // the memory of a small box.
            .setPrioritizeTimeOverSizeThresholds(!film)
            .build()

        // Http alone was enough while everything played came off a portal. A
        // recording is a file on a drive, and a player that only knows how to
        // open http:// simply refuses it - which is why a recording that had
        // written perfectly would not play back. DefaultDataSource opens files,
        // content and assets as well, and hands anything network-shaped to the
        // same http factory as before.
        val sourceFactory = DefaultDataSource.Factory(this, httpFactory)

        /*
         * A SECOND CHANCE FOR AWKWARD VIDEO.
         *
         * A recording joined from thousands of pieces has a join every thirty
         * seconds, and after a run of reconnects some of those joins are
         * untidy. The television's own decoder is fast and fussy: hand it
         * something it dislikes and it stops producing pictures while the
         * sound carries on, which is the worst way to fail because it looks
         * like it is working.
         *
         * Decoder fallback lets it hand the job to a slower, more forgiving
         * one rather than giving up.
         */
        /*
         * THE FORGIVING DECODER, FOR RECORDINGS.
         *
         * A recorded stream is not a broadcast: it has been cut and rejoined
         * thousands of times, and the television's own decoder - built for
         * speed on clean input - stops producing pictures when it meets a join
         * it dislikes, or takes the whole app down with it. Neither failure
         * leaves anything behind to read.
         *
         * Android also ships a software decoder. It is slower and uses more of
         * the processor, which for 720p on this hardware is of no consequence,
         * and it will chew through joins that the hardware one refuses.
         *
         * So recordings ask for software first and fall back to hardware;
         * live television is untouched and still uses the fast path.
         */
        val renderers = DefaultRenderersFactory(this)
            .setEnableDecoderFallback(true)
            .apply {
                if (playlist) {
                    setMediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
                        val all = MediaCodecUtil.getDecoderInfos(
                            mimeType, requiresSecureDecoder, requiresTunnelingDecoder
                        )
                        val software = all.filter { !it.hardwareAccelerated }
                        val hardware = all.filter { it.hardwareAccelerated }
                        // Software first where there is one, then everything
                        // else - so this can only ever add an option. Unless
                        // software has already failed here: then the other
                        // way round.
                        if (hardwareFirst) hardware + software else software + hardware
                    }
                }
            }

        val exo = ExoPlayer.Builder(this, renderers)
            .setMediaSourceFactory(DefaultMediaSourceFactory(sourceFactory))
            .setLoadControl(loadControl)
            .setAudioAttributes(AudioAttributes.DEFAULT, /* handleAudioFocus= */ true)
            .build()

        if (playlist) {
            droppedTotal = 0
            droppedRun = 0
            droppedRunStartedAt = 0L
            exo.addAnalyticsListener(object : AnalyticsListener {
                override fun onVideoDecoderInitialized(
                    eventTime: AnalyticsListener.EventTime,
                    decoderName: String,
                    initializedTimestampMs: Long,
                    initializationDurationMs: Long
                ) {
                    // The name says which kind took the job: c2.android.* and
                    // OMX.google.* are the software ones.
                    PlaybackLog.add(
                        this@PlayerActivity,
                        "decoder in use: " + decoderName +
                            (if (hardwareFirst) "  (television's own first)" else "  (software first)")
                    )
                }

                /*
                 * A PICTURE THAT CANNOT KEEP UP.
                 *
                 * A sports recording at sixty pictures a second is twice the
                 * work of an ordinary programme, and the software decoder
                 * falls behind on it. Nothing fails and nothing is reported:
                 * the player quietly throws away the pictures that arrive too
                 * late, and what the viewer sees is a recording with nothing
                 * wrong with it jittering all the way through.
                 *
                 * The player does count what it throws away. A join between
                 * parts costs a handful; a decoder that is not up to the job
                 * loses them continuously. So a hundred lost inside twenty
                 * seconds, on the software path, is taken as the second case:
                 * the recording is opened again where it was on the
                 * television's own decoder, and recordings from the same
                 * place start there next time.
                 */
                override fun onDroppedVideoFrames(
                    eventTime: AnalyticsListener.EventTime,
                    droppedFrames: Int,
                    elapsedMs: Long
                ) {
                    if (player !== exo) return
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (droppedRunStartedAt == 0L || now - droppedRunStartedAt > DROP_WINDOW_MS) {
                        droppedRunStartedAt = now
                        droppedRun = 0
                    }
                    droppedRun += droppedFrames
                    droppedTotal += droppedFrames
                    PlaybackLog.add(
                        this@PlayerActivity,
                        "dropped " + droppedFrames + " frames in " + elapsedMs + "ms  (" +
                            droppedTotal + " so far)  at " + exo.currentPosition + "ms"
                    )
                    if (!hardwareFirst && !chasing && droppedRun >= DROP_LIMIT) {
                        hardwareFirst = true
                        prefs.rememberRecordingDroppedFrames(recordingSource)
                        PlaybackLog.add(
                            this@PlayerActivity,
                            "software decoder cannot keep up - opening again on the television's own decoder"
                        )
                        releasePlayer()
                        startPlayback()
                    }
                }
            })
        }

        exo.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                if (playlist) {
                    PlaybackLog.add(
                        this@PlayerActivity,
                        "ERROR " + error.errorCodeName + ": " + (error.message ?: "no detail") +
                            "  cause: " + (error.cause?.javaClass?.simpleName ?: "none") +
                            " " + (error.cause?.message ?: "")
                    )
                }
                // Late word from a player we have already moved on from - a
                // channel change tearing one down often ends in an error.
                if (player !== exo) return
                if (!playlist) {
                    liveLog(
                        "ERROR " + error.errorCodeName + ": " + (error.message ?: "no detail") +
                            " (" + (error.cause?.message ?: "") + ")"
                    )
                }
                /*
                 * WHEN THE FORGIVING DECODER IS NOT UP TO IT.
                 *
                 * Software decoding was chosen for recordings on a Shield,
                 * where it costs nothing. A Google TV has a fraction of the
                 * processor and memory: handed full 1080p it buffers, and
                 * then the system takes the decoder away altogether - "could
                 * not play", DECODING_RESOURCES_RECLAIMED - on a recording
                 * with nothing wrong with it.
                 *
                 * So a decoder failure on the software path is not the end:
                 * the recording is opened again where it was, on the
                 * television's own decoder, and the box remembers so the next
                 * recording starts there. A strong box never gets here.
                 */
                if (playlist && !hardwareFirst &&
                    error.errorCode >= PlaybackException.ERROR_CODE_DECODER_INIT_FAILED &&
                    error.errorCode < PlaybackException.ERROR_CODE_DECODER_INIT_FAILED + 1000
                ) {
                    hardwareFirst = true
                    prefs.softwareDecoderFailed = true
                    PlaybackLog.add(
                        this@PlayerActivity,
                        "software decoder gave up - opening again on the television's own decoder"
                    )
                    releasePlayer()
                    startPlayback()
                    return
                }
                if (chasing && chaseRestarts < 5) {
                    // Still being recorded: a bad read of a playlist that is
                    // being rewritten every minute is not the end of the
                    // programme. Pick up where it was.
                    restartChase(exo, exo.currentPosition)
                    return
                }
                if (playlist) {
                    // Say which part it choked on and why; "could not play"
                    // on its own has never helped anybody work out what to do.
                    val why = error.errorCodeName + " - " + (error.message ?: "no detail")
                    showStatus(getString(R.string.could_not_play_detail, title, why))
                    return
                }
                // A wobbly feed is not a dead feed. Try the same stream again a couple
                // of times, then fall through to the other container (.m3u8 vs .ts),
                // and only give up once nothing is left.
                recover()
            }

            override fun onMediaItemTransition(item: MediaItem?, reason: Int) {
                if (player !== exo) return
                if (playlist) {
                    PlaybackLog.add(
                        this@PlayerActivity,
                        "moved to item " + exo.currentMediaItemIndex + " of " + exo.mediaItemCount
                    )
                }
                // Keep a good lead in front of wherever it has got to, so the
                // join between parts is never waiting on the drive.
                val left = exo.mediaItemCount - exo.currentMediaItemIndex
                if (left < BATCH / 2) addNextBatch(exo)
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (player !== exo) return
                if (playlist && playbackState == Player.STATE_READY) {
                    // Worth knowing which decoder took the job, since that is
                    // the whole question with these files.
                    PlaybackLog.add(
                        this@PlayerActivity,
                        "video decoder: " + (exo.videoFormat?.sampleMimeType ?: "none") +
                            " " + (exo.videoFormat?.width ?: 0) + "x" + (exo.videoFormat?.height ?: 0) +
                            "  " + (exo.videoFormat?.frameRate?.takeIf { it > 0f }?.let { it.toInt().toString() + " a second" } ?: "rate not stated")
                    )
                }
                if (playlist) {
                    val named = when (playbackState) {
                        Player.STATE_IDLE -> "idle"
                        Player.STATE_BUFFERING -> "buffering"
                        Player.STATE_READY -> "ready"
                        Player.STATE_ENDED -> "ended"
                        else -> playbackState.toString()
                    }
                    PlaybackLog.add(
                        this@PlayerActivity,
                        named + "  at " + exo.currentPosition + "ms  item " +
                            exo.currentMediaItemIndex + " of " + exo.mediaItemCount +
                            "  length " + exo.duration + "ms"
                    )
                }
                if (!playlist && kind == Kind.LIVE) {
                    val ahead = (exo.bufferedPosition - exo.currentPosition).coerceAtLeast(0L)
                    val named = when (playbackState) {
                        Player.STATE_BUFFERING -> "spinner"
                        Player.STATE_READY -> "picture"
                        Player.STATE_ENDED -> "feed ended"
                        Player.STATE_IDLE -> "idle"
                        else -> playbackState.toString()
                    }
                    val since = if (tuneStartedAt > 0L)
                        String.format(java.util.Locale.US, "%.1f", (android.os.SystemClock.elapsedRealtime() - tuneStartedAt) / 1000.0)
                    else "?"
                    liveLog(named + "  " + since + "s after opening, " + (ahead / 100L) / 10.0 + "s in hand")
                }
                when (playbackState) {
                    Player.STATE_BUFFERING -> {
                        showLoading()
                        // At the end of what has been recorded so far: the
                        // spinner is the recorder, not a fault, and it says so.
                        val length = exo.duration
                        if (chasing && length > 0L && length - exo.currentPosition < 5_000L) {
                            showStatus(getString(R.string.recording_caught_up))
                        }
                    }
                    Player.STATE_READY -> {
                        retriesOnCurrentUrl = 0
                        playedCurrentUrl = true
                        hideStatus()
                        if (prefs.startTiming && kind == Kind.LIVE && !playlist &&
                            !tuneTimed && tuneStartedAt > 0L
                        ) {
                            tuneTimed = true
                            val seconds = (android.os.SystemClock.elapsedRealtime() - tuneStartedAt) / 1000.0
                            val how = if (steadyFeed != null) "new feed" else "old way"
                            val tries = if (tuneAttempts > 1) ", $tuneAttempts tries" else ""
                            android.widget.Toast.makeText(
                                this@PlayerActivity,
                                String.format(java.util.Locale.US, "Started in %.1f s - %s%s", seconds, how, tries),
                                android.widget.Toast.LENGTH_LONG
                            ).show()
                        }
                        if (!hasSeeked && resumeFrom > 0L) {
                            hasSeeked = true
                            /*
                             * A RESUME POINT MUST BE SOMEWHERE IN THE
                             * RECORDING.
                             *
                             * Seeking past the end makes the player report
                             * "ended" at once, and the screen closes without a
                             * word - a black flash and back to where you came
                             * from, which is indistinguishable from a broken
                             * recording and sent us hunting through the files
                             * for an evening.
                             *
                             * It happens when the remembered position came from
                             * a playlist that lied about its length: a repair
                             * once rebuilt four hours as thirty-nine days, and
                             * a position saved against that is hours past the
                             * real end.
                             *
                             * So the position is only used when the player
                             * knows the length and the position sits inside it,
                             * with a little room at the end. Otherwise the
                             * recording starts from the beginning, which is
                             * always better than not starting at all.
                             */
                            /*
                             * A RECORDING IS NOT WORTH SEEKING INTO.
                             *
                             * These files carry no index, so the player guesses
                             * a position from the average rate - and on a
                             * recording stitched together from thousands of
                             * pieces that guess is wildly out: asked for two
                             * minutes in, it landed at fourteen. Worse, the
                             * seek itself is where it tends to fall over.
                             *
                             * Starting at the beginning is a small annoyance;
                             * not playing at all is not.
                             */
                            val length = exo.duration
                            val joined = urls.size == 1 && urls[0].endsWith("whole.ts")
                            val sensible = !joined && length > 0L && resumeFrom < length - 10_000L
                            if (sensible) {
                                exo.seekTo(resumeFrom)
                            } else if (contentId.isNotBlank()) {
                                // Forget it, so this cannot happen twice.
                                prefs.removePosition(kind, contentId)
                            }
                        }
                    }
                    Player.STATE_ENDED -> {
                        // (The playlist route never ends while the recorder
                        // runs - it waits for the next part itself - so an
                        // end there means the recording has just finished.)
                        if (playlist && contentId.startsWith("rec:") &&
                            RecorderService.isRecording && !chasing
                        ) {
                            // Caught up with a recording that is still being
                            // written. The end of the file is not the end of the
                            // programme - wait for the next chunk to finish and
                            // carry on, rather than dropping the viewer back to
                            // the guide mid-match.
                            waitForMoreRecording()
                            return
                        }
                        if (kind == Kind.LIVE) {
                            // A live channel never really "ends" - the feed dropped.
                            // Reconnect instead of closing the player.
                            recover()
                        } else if (contentId.startsWith("rec:") && exo.currentPosition < 8_000L) {
                            /*
                             * A RECORDING THAT ENDS BEFORE IT STARTS.
                             *
                             * "Ended" closes the screen, which is right at the
                             * end of a film and wrong here: a four-hour
                             * recording that reports the end within a few
                             * seconds has not been watched, it has failed to
                             * open - and closing silently sends somebody back
                             * to the list believing the recording is ruined.
                             *
                             * The parts are almost always fine. So it says what
                             * it saw instead, which is the difference between
                             * a mystery and a fix.
                             */
                            val detail = getString(
                                R.string.recording_ended_early,
                                urls.size,
                                (exo.currentPosition / 1000L).toInt()
                            )
                            showStatus(detail)
                            exo.stop()
                        } else {
                            // Played through to the end: a film or an episode
                            // that got past its first minute counts as watched,
                            // so the series page can tick it off. One that
                            // ended inside a minute did not play - forget it.
                            if (contentId.isNotBlank() && !contentId.startsWith("rec:") &&
                                exo.currentPosition > 60_000L
                            ) {
                                prefs.markWatched(kind, contentId)
                            } else if (contentId.isNotBlank()) {
                                prefs.removePosition(kind, contentId)
                            }
                            finish()
                        }
                    }
                    else -> Unit
                }
            }
        })

        playerView.player = exo
        player = exo
        if (playlist) {
            // A recording: every chunk handed over at once, so it plays through
            // as one programme rather than stopping at the end of each ten
            // minutes.
            /*
             * A WINDOW, NOT THE WHOLE RECORDING.
             *
             * A four-hour recording interrupted by a run of reconnects came
             * out as two thousand one hundred and twenty-three pieces, and
             * handing all of them over at once quietly killed the app: no
             * error, no crash report, just a black screen and back to the home
             * page, because Android reclaims an app that asks for too much
             * rather than letting it fall over.
             *
             * So the player is given the first two hundred and topped up as it
             * goes. It plays through as one programme exactly as before; it
             * simply never holds more than a few minutes of queue in hand.
             */
            queued = 0
            PlaybackLog.start(this, "recording: " + title + " - " + urls.size + " item(s)")
            PlaybackLog.add(this, "first: " + (urls.firstOrNull() ?: "none"))
            PlaybackLog.add(this, "resume point: " + resumeFrom + "ms")
            if (chasing) {
                /*
                 * STILL BEING RECORDED.
                 *
                 * The playlist has no end yet, so the player would treat it
                 * as live television and open at the newest part. The viewer
                 * asked for the beginning, so that is asked for before the
                 * playlist is even read - a position given early is kept as
                 * "this far from the start" once the length is known. A
                 * remembered position, if there is one, takes over when the
                 * picture arrives, exactly as for a finished recording.
                 */
                PlaybackLog.add(this, "recording still running - following the playlist from the start")
                chaseFactory = sourceFactory
                chaseRestarts = 0
                queued = urls.size
                exo.setMediaSource(chaseSource(sourceFactory, urls[0]))
                exo.seekTo(0L)
            } else {
                addNextBatch(exo)
            }
        } else {
            val address = urls[urlIndex]
            if (contentId.startsWith(CatchUpActivity.CONTENT_PREFIX)) {
                // Which spelling of the address the portal answers to is the
                // one thing that cannot be known in advance, so it is written
                // down. The login is left out of what is kept.
                if (urlIndex == 0 && tuneAttempts == 1) PlaybackLog.start(this, "catch-up: " + title)
                val form = when {
                    address.contains("timeshift.php") -> "timeshift.php"
                    address.endsWith(".m3u8") -> "timeshift .m3u8"
                    else -> "timeshift .ts"
                }
                PlaybackLog.add(this, "opening " + form + " (" + (urlIndex + 1) + " of " + urls.size + ")")
            }
            /*
             * A DROP THE VIEWER NEVER SEES.
             *
             * Given the address, the player keeps the connection itself, and
             * when the portal lets go of it the player can only report an
             * error and be rebuilt - a freeze, a spinner, and the channel
             * starting over. That is the buffering people notice.
             *
             * The portal answers a reconnect with the last several seconds
             * over again, and the player is always a few seconds behind live
             * with that much in hand. So the app keeps the connection instead:
             * when it drops, or goes quiet, it is reopened and joined at the
             * exact packet it stopped on while the player carries on from what
             * it already holds. This is the engine Multiview and the recorder
             * already run on.
             *
             * It is for the raw feed only. If the address never opens the feed
             * says so, and the old path - next address, playlist form - takes
             * over as it always did. The watchdog above stays as it is: if the
             * picture stops anyway, it still starts the channel afresh.
             */
            val steady = kind == Kind.LIVE && prefs.steadyLive && steadyThisTune &&
                address.startsWith("http") && !address.contains(".m3u8")
            if (steady) {
                val feed = LineFeed(address, steadyLine, Config.USER_AGENT, 2, STEADY_QUIET_MS) {
                    // A recording has first call on a one-connection line.
                    !RecorderService.isRecording
                }
                steadyFeed = feed
                lineConnects = 0
                lineJoins = 0
                lineGaps = 0
                lineClocks = 0
                lineRepeats = 0
                val uri = android.net.Uri.parse(address)
                exo.setMediaSource(
                    ProgressiveMediaSource.Factory(DataSource.Factory { FeedDataSource(feed, uri) })
                        .createMediaSource(MediaItem.fromUri(uri))
                )
                feed.start()
            } else {
                exo.setMediaItem(MediaItem.fromUri(address))
            }
        }
        exo.prepare()
        exo.playWhenReady = true

        // Keep an eye on the picture for recordings, where the joins live.
        if (playlist) {
            lastFrames = -1L
            lastFrameCheck = 0L
            freezeNudges = 0
            handler.removeCallbacks(freezeWatch)
            handler.postDelayed(freezeWatch, 5_000L)
        }

        showLoading()
    }

    /**
     * Reconnect after a drop-out. Same stream a few times, then the next container,
     * and only then admit defeat. Live channels keep retrying rather than closing.
     */
    private fun recover() {
        // If this URL never produced a picture in the first place, re-trying it is
        // just dead time on the loading spinner - go straight to the next container.
        val worthRetrying = playedCurrentUrl && retriesOnCurrentUrl < RETRIES_PER_URL
        if (worthRetrying) {
            retriesOnCurrentUrl++
            showLoading()
            restartAfter(RETRY_DELAY_MS)
            return
        }

        retriesOnCurrentUrl = 0
        playedCurrentUrl = false
        urlIndex++
        if (urlIndex < urls.size) {
            showLoading()
            restartAfter(FAILOVER_DELAY_MS)
            return
        }

        if (kind == Kind.LIVE) {
            // Start the whole cycle again rather than dumping the viewer out of a
            // channel that may well come back.
            urlIndex = 0
            showStatus(getString(R.string.reconnecting, title))
            restartAfter(LIVE_RECONNECT_DELAY_MS)
        } else {
            showStatus(getString(R.string.could_not_play, title))
        }
    }

    /** A retry, held so a channel change can call it off before it fires. */
    private fun restartAfter(delayMs: Long) {
        cancelPendingRetry()
        // Let go of the failed stream now rather than in four seconds' time - on a
        // one-connection line that socket is the thing being waited for. Posted,
        // because this is reached from inside the player's own callback.
        playerView.post { if (!isFinishing) releasePlayer() }
        val retry = Runnable {
            pendingRetry = null
            if (!isFinishing) startPlayback()
        }
        pendingRetry = retry
        playerView.postDelayed(retry, delayMs)
    }

    private fun cancelPendingRetry() {
        pendingRetry?.let { playerView.removeCallbacks(it) }
        pendingRetry = null
    }

    /**
     * Where a recording comes from: the recorder's address for one played over
     * the network, "this box" for one on the box's own drive.
     */
    private fun recordingSourceOf(address: String?): String {
        if (address == null) return ""
        if (!address.startsWith("http://") && !address.startsWith("https://")) return "this box"
        return runCatching { android.net.Uri.parse(address).host }.getOrNull() ?: ""
    }

    private fun releasePlayer() {
        val feed = steadyFeed
        steadyFeed = null
        feed?.close()
        player?.let {
            player = null          // cleared first, so its parting errors are ignored
            // Films and episodes must come back where they were: a reconnect, or
            // a trip to the home screen, rebuilds the player from scratch.
            if (kind != Kind.LIVE) {
                val at = it.currentPosition
                if (at > 0L) {
                    resumeFrom = at
                    hasSeeked = false
                }
            }
            it.stop()
            it.release()
        }
        playerView.player = null
    }

    /** One cheap call to the guide so the viewer knows what they just tuned into. */
    private fun showNowPlaying() {
        val forChannel = contentId
        guideJob?.cancel()
        guideJob = lifecycleScope.launch {
            val listings = withContext(Dispatchers.IO) {
                runCatching { client.nowNext(forChannel) }.getOrDefault(emptyList())
            }
            // The viewer has moved on while the guide was being fetched.
            if (forChannel != contentId) return@launch
            val now = System.currentTimeMillis()
            val current = listings.firstOrNull { it.nowPlaying }
                ?: listings.firstOrNull { it.start <= now && (it.end <= 0L || it.end > now) }
                ?: listings.firstOrNull()
                ?: return@launch

            nowPlayingLabel.text = getString(R.string.now_playing_label, current.title)
            nowPlayingLabel.visibility = View.VISIBLE
            nowPlayingLabel.removeCallbacks(hideNowPlaying)
            nowPlayingLabel.postDelayed(hideNowPlaying, 8_000L)
        }
    }

    /**
     * The live channel's own line in the playback log.
     *
     * The recordings log ended a run of wrong theories in one reading; live
     * television had nothing of the kind, so "it buffers" could only ever be
     * argued about. Every spinner, every picture, every reconnect and the
     * seconds in hand at each - read from Settings, Last playback.
     */
    private fun liveLog(line: String) {
        val catchUp = contentId.startsWith(CatchUpActivity.CONTENT_PREFIX)
        if ((kind != Kind.LIVE && !catchUp) || playlist) return
        PlaybackLog.add(this, line)
    }

    private fun showLoading() {
        // Deliberately does not touch the controls: a rebuffer must not snatch
        // them away from under someone reaching for the subtitles button.
        loadingView.visibility = View.VISIBLE
        statusLabel.visibility = View.GONE
    }

    private fun showStatus(message: String) {
        loadingView.visibility = View.GONE
        statusLabel.text = message
        statusLabel.visibility = View.VISIBLE
    }

    private fun hideStatus() {
        loadingView.visibility = View.GONE
        statusLabel.visibility = View.GONE
    }

    companion object {
        /**
         * Parts handed to the player at a time.
         *
         * Two hundred is roughly an hour of thirty-second pieces, or twenty
         * minutes of the short ones a reconnect-heavy recording produces -
         * plenty of lead, and small enough that the count never matters.
         */
        private const val BATCH = 200

        /** This many pictures thrown away inside the window means the decoder is not keeping up. */
        private const val DROP_LIMIT = 100
        private const val DROP_WINDOW_MS = 20_000L

        private const val RETRIES_PER_URL = 2
        private const val RETRY_DELAY_MS = 1_200L
        private const val FAILOVER_DELAY_MS = 250L
        private const val LIVE_RECONNECT_DELAY_MS = 4_000L

        /** How long the presses must stop for before the channel actually changes. */
        private const val CHANNEL_SETTLE_MS = 600L

        /**
         * How often to tell the website what is on and look for a request.
         *
         * Six seconds is the slowest that still feels like pressing a button
         * rather than sending a letter, and it costs a few hundred bytes -
         * less than a tenth of a second of the video already streaming.
         */
        private const val CAST_POLL_MS = 6_000L

        /** How long the question waits for somebody who may not be there. */
        private const val CAST_ASK_MS = 20_000L

        /** How long the picture may sit still before it counts as a stall. */
        /** How often to look for another finished chunk of a live recording. */
        private const val CHUNK_WAIT_MS = 4_000L

        /** How often to look for a recording having started underneath us. */
        private const val RECORDING_CHECK_MS = 2_000L

        /**
         * How long the spinner may sit before the connection is thrown away.
         *
         * This used to be three seconds, and it was the other half of the
         * buffering: a feed catching its breath for four seconds - which the
         * bought players simply wait out - was treated as dead, torn down and
         * opened again from scratch, so the viewer got a spinner, a reconnect,
         * a fresh short start and often a second spinner. Ten seconds is
         * still well short of the socket's own timeout, and a feed that has
         * sent nothing for ten seconds really has gone.
         */
        private const val STALL_MS = 10_000L

        /**
         * How long a picture may sit frozen while the player insists it is
         * playing. Three seconds: long enough that a feed catching its breath is
         * not thrown away, short enough that nobody reaches for the remote first.
         */
        private const val FROZEN_MS = 3_000L
        private const val STALL_CHECK_MS = 1_000L

        /** A live connection silent for this long is reopened behind the player's back. */
        private const val STEADY_QUIET_MS = 5_000L

        /** How often to look for a followed team's game about to start. */
        private const val TEAM_CHECK_MS = 30_000L

        /** How often the place in a film or episode is written down while it plays. */
        private const val POSITION_SAVE_MS = 30_000L

        private const val EXTRA_URLS = "extra_urls"
        private const val EXTRA_PLAYLIST = "extra_playlist"
        private const val EXTRA_TITLE = "extra_title"
        private const val EXTRA_KIND = "extra_kind"
        private const val EXTRA_CONTENT_ID = "extra_content_id"
        private const val EXTRA_CATEGORY = "extra_category"

        /**
         * The channel surfing ended on, so backing out lands the remote there
         * rather than on the channel that was first opened.
         */
        private var landedOn: String = ""

        fun consumeChannelLandedOn(): String {
            val id = landedOn
            landedOn = ""
            return id
        }

        /** Plays a recording: its chunks, in order, as one programme. */
        fun startPlaylist(
            context: Context,
            urls: List<String>,
            title: String,
            contentId: String
        ) {
            context.startActivity(
                Intent(context, PlayerActivity::class.java)
                    .putStringArrayListExtra(EXTRA_URLS, ArrayList(urls))
                    .putExtra(EXTRA_TITLE, title)
                    .putExtra(EXTRA_KIND, Kind.VOD.name)
                    .putExtra(EXTRA_CONTENT_ID, contentId)
                    .putExtra(EXTRA_PLAYLIST, true)
            )
        }

        fun start(
            context: Context,
            urls: List<String>,
            title: String,
            kind: Kind,
            contentId: String,
            /** Which Live TV category this came from, so up and down can change channel. */
            category: String = ""
        ) {
            /*
             * THE ONE CONNECTION, GUARDED IN ONE PLACE.
             *
             * This check used to live inside the player, where it caught the
             * up/down channel change and nothing else - so the guide, the
             * channel list, search and the phone all walked straight past it
             * and opened a second stream. On a one-connection line that means
             * the portal throws one of them off, and the two spend the evening
             * knocking each other over: the viewer sees a channel buffering
             * every ten seconds and the recording fills up with one-second
             * holes.
             *
             * Every route into a channel comes through here, so here is where
             * it belongs. Same channel as the recording: watch what is already
             * being written to the drive, which costs no connection at all.
             * Different channel: say why, and leave the recording alone.
             */
            if (kind == Kind.LIVE && RecorderService.isRecording) {
                if (contentId.isNotBlank() && contentId == RecorderService.activeStreamId) {
                    val live = RecordingStore.all(context).firstOrNull { it.isRecording }
                    val running = live?.playlistFile(context)
                    val parts = if (running != null) listOf(running)
                        else live?.playableFiles(context).orEmpty()
                    if (parts.isNotEmpty()) {
                        android.widget.Toast.makeText(
                            context,
                            R.string.record_watching_recording,
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                        startPlaylist(
                            context,
                            urls = parts.map { android.net.Uri.fromFile(it).toString() },
                            title = title,
                            contentId = "rec:" + (live?.id ?: "")
                        )
                        return
                    }
                }
                android.widget.Toast.makeText(
                    context,
                    R.string.record_busy_watching,
                    android.widget.Toast.LENGTH_LONG
                ).show()
                return
            }

            context.startActivity(
                Intent(context, PlayerActivity::class.java)
                    .putStringArrayListExtra(EXTRA_URLS, ArrayList(urls))
                    .putExtra(EXTRA_TITLE, title)
                    .putExtra(EXTRA_KIND, kind.name)
                    .putExtra(EXTRA_CONTENT_ID, contentId)
                    .putExtra(EXTRA_CATEGORY, category)
            )
        }
    }
}

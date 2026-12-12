package es.miscanales

import androidx.core.content.edit
import androidx.activity.OnBackPressedCallback
import android.os.Looper
import android.os.Handler
import android.util.Log
import android.Manifest
import android.annotation.SuppressLint
import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.util.Rational
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlin.math.abs

/**
 * El reproductor propio: el reproductor oficial de YouTube (el de los vídeos insertados en webs)
 * dentro de la app. Atrás vuelve siempre a Mis Canales, y al acabar el vídeo también, sin recomendaciones.
 *
 * La pantalla es solo la página web, sin Compose ni nada más detrás o encima: en algunas teles
 * (el Fire TV, por ejemplo) el vídeo se pinta en una capa aparte por detrás de la ventana, y
 * cualquier fondo que haya entre medias lo tapa: se oye, pero se ve negro. El título y la barra
 * de progreso están dentro de la propia página.
 */
class PlayerActivity : ComponentActivity() {
    private var web: WebView? = null
    private var vid = ""
    private var tv = false

    /**
     * Mis Canales Kids: su propio progreso (sin sincronizar), sin salidas a YouTube, sin ventana
     * flotante ni sonido con la pantalla apagada, y con el tiempo del día contado ([kidsLimit] min).
     */
    private var kids = false

    /** De quién es lo que se ve: ahí se guardan los vistos, por dónde va y los subtítulos. */
    private var profile = Profile.Main
    private var kidsLimit = 0
    private var playingSince = 0L

    /** Reproducción continua: los siguientes vídeos de la lista desde la que se abrió este. */
    private val queue = ArrayDeque<QueueItem>()

    /** Los que ya han sonado antes de este, para volver con "anterior" (el último, el más reciente). */
    private val history = ArrayDeque<QueueItem>()

    /** El que está puesto. */
    private var item = QueueItem("", "")
    private var autoNext = false
    private var sponsorBlock = true
    /** Si el vídeo trae doblaje al español, ponerlo (el ajuste de "Audio en español"). */
    private var spanishAudio = true
    /** En la tele, si la app retoca la página del reproductor (calidad, etc.). Se quita si YouTube da error. */
    private var patchEmbed = true
    /** Ya se ha recargado una vez el reproductor tras un error. */
    private var retried = false
    /** Vuelve a cargar la página del reproductor con el vídeo de ahora (para probar sin retocar). */
    private var reloadPlayer: (() -> Unit)? = null
    private var nextPending = false
    private val handler = Handler(Looper.getMainLooper())
    private val playNextLater = Runnable { playNext() }

    // Solo en la variante de prueba (depurable), para el emulador, donde YouTube no deja reproducir:
    // hacer como si el vídeo acabase a los test_end_after segundos y no hacer caso de los errores.
    private val testPrefs get() = if (BuildConfig.DEBUG) getSharedPreferences(PREFS, MODE_PRIVATE) else null
    private val simulateEnd = Runnable { onEnded() }

    private fun simulateEndLater() {
        val seconds = testPrefs?.getInt("test_end_after", 0) ?: 0
        if (seconds > 0) handler.postDelayed(simulateEnd, seconds * 1000L)
    }

    /** En el móvil: seguir sonando con la pantalla apagada o desde la ventana flotante. */
    private var keepPlaying = false

    // por dónde va el vídeo, para seguir otro día (y en otro aparato) donde lo dejaste
    private var videoTitle = ""
    private var lastPos = 0
    private var lastDur = 0
    private var lastSaved = 0L
    private var ended = false
    private val scope = MainScope()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        vid = intent.getStringExtra(EXTRA_VID) ?: run {
            finish()
            return
        }
        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        videoTitle = title
        sponsorBlock = intent.getBooleanExtra(EXTRA_SPONSORBLOCK, true)
        kids = intent.getBooleanExtra(EXTRA_KIDS, false)
        profile = Profile.of(intent.getStringExtra(EXTRA_PROFILE))
        spanishAudio = getSharedPreferences(profile.prefs, MODE_PRIVATE).getBoolean(SPANISH_AUDIO, true)
        // si hace poco YouTube no aceptó en esta tele la página retocada (error 5), tal cual de entrada
        patchEmbed = TV_DESKTOP
        autoNext = intent.getBooleanExtra(EXTRA_AUTONEXT, false)
        queue.clear()
        intent.getStringExtra(EXTRA_QUEUE)?.let { saved ->
            runCatching { queueJson.decodeFromString(ListSerializer(QueueItem.serializer()), saved) }.getOrNull()?.let(queue::addAll)
        }
        history.clear()
        intent.getStringExtra(EXTRA_HISTORY)?.let { saved ->
            runCatching { queueJson.decodeFromString(ListSerializer(QueueItem.serializer()), saved) }.getOrNull()?.let(history::addAll)
        }
        kidsLimit = intent.getIntExtra(EXTRA_KIDS_LIMIT, 0)
        // desde un momento concreto (mandado desde el móvil) o donde lo dejaste (si no lo acabaste)
        val forced = intent.getIntExtra(EXTRA_START, -1)
        val saved = Progresses.get(this, vid, kids, profile)
        val start = when {
            forced >= 0 -> forced
            saved != null && saved.started -> saved.pos
            else -> 0
        }
        lastPos = start
        if (start > 0) {
            val text = if (forced >= 0) "Desde el móvil (${clock(start)})" else "Sigues por donde ibas (${clock(start)})"
            Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
        }
        val channel = intent.getStringExtra(EXTRA_CHANNEL).orEmpty()
        val subtitles = intent.getBooleanExtra(EXTRA_SUBTITLES, false)
        val stats = intent.getStringExtra(EXTRA_STATS).orEmpty()
        val description = intent.getStringExtra(EXTRA_DESCRIPTION).orEmpty()
        item = intent.getStringExtra(EXTRA_ITEM)
            ?.let { runCatching { queueJson.decodeFromString(QueueItem.serializer(), it) }.getOrNull() }
            ?.takeIf { it.vid == vid }
            ?: QueueItem(vid, title, channelName = channel, stats = stats)
        // al historial (Kids no tiene); si solo se ha girado la pantalla, ya estaba
        if (!kids && savedInstanceState == null) History.of(profile).add(this, item.toVideo())
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        current = this
        tv = isTv()
        keepPlaying = !tv && !kids && intent.getBooleanExtra(EXTRA_BACKGROUND, false)
        if (!tv && !kids) {
            showBars(resources.configuration.orientation)
            // al salir de la app (Home), el vídeo sigue en una ventana flotante
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) setPictureInPictureParams(pipParams())
        }
        if (keepPlaying) {
            // el aviso con los controles necesita permiso a partir de Android 13
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
            }
            // mantiene la app viva con la pantalla apagada, con play y pausa en la pantalla de bloqueo
            PlaybackService.start(this, title, channel)
        }
        val webView = createWebView(title, channel, subtitles, tv, stats, description, start, cast = !tv && !kids && readHaConfig(this, profile) != null)
        if (tv) {
            // en la tele, la página sola en la ventana (con algo detrás, en Fire TV el vídeo se ve negro)
            setContentView(webView)
        } else {
            // en el móvil, dentro de un marco que deja sitio a las barras y a la cámara
            val root = FrameLayout(this)
            root.addView(webView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
                val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                WindowInsetsCompat.CONSUMED
            }
            setContentView(root)
        }
        loadSegments(vid)
        simulateEndLater()
        // en el móvil (no en Kids), Atrás deja el vídeo en la ventana flotante y se sigue por la app
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!nextPending && !tv && !kids && minimize()) return
                finish()
            }
        })
        // si lo has seguido viendo en otro aparato, salta a donde lo dejaste allí
        val config = readHaConfig(this, profile).takeIf { !kids }
        if (config != null && forced < 0) {
            scope.launch {
                val remote = runCatching { ProgressSync.fetch(config)[vid] }.getOrNull() ?: return@launch
                val local = Progresses.get(this@PlayerActivity, vid, profile = profile)
                if (remote.started && (local == null || remote.at > local.at) && abs(remote.pos - lastPos) > 10) {
                    web?.evaluateJavascript("jumpTo(${remote.pos})", null)
                    Toast.makeText(this@PlayerActivity, "Sigues por donde ibas en otro aparato (${clock(remote.pos)})", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    /** Los patrocinios de [video] para saltarlos (si está puesto SponsorBlock). */
    private fun loadSegments(video: String) {
        if (!sponsorBlock) return
        scope.launch {
            val segments = SponsorBlock.segments(video)
            if (segments.isNotEmpty() && video == vid) web?.evaluateJavascript("setSegments(${segments.toJson()})", null)
        }
    }

    /** A la ventana flotante (en el móvil). Devuelve si se ha podido. */
    fun minimize(): Boolean {
        if (tv || kids || isInPictureInPictureMode) return false
        return runCatching { enterPictureInPictureMode(pipParams()) }.getOrDefault(false)
    }

    /** Al acabar un vídeo con más en la lista: "Siguiente: …" unos segundos, y el siguiente. */
    private fun announceNext() {
        val next = queue.firstOrNull() ?: return
        nextPending = true
        web?.evaluateJavascript("showNext(${js(next.title)}, $NEXT_SECONDS, $tv)", null)
        handler.postDelayed(playNextLater, NEXT_SECONDS * 1000L)
    }

    /** "Cancelar" en el aviso del siguiente: se acaba aquí, como sin reproducción continua. */
    fun cancelNext() {
        handler.removeCallbacks(playNextLater)
        nextPending = false
        finish()
    }

    /** El siguiente de la lista, en el mismo reproductor (sin salir; también en la ventana flotante o con la pantalla apagada). */
    fun playNext() {
        handler.removeCallbacks(playNextLater)
        nextPending = false
        val next = queue.removeFirstOrNull() ?: return finish()
        history.addLast(item)
        while (history.size > MAX_QUEUE) history.removeFirst()
        switchTo(next, "Siguiente")
    }

    /** "Siguiente" a mano (el mando, los botones del móvil, el aviso, los auriculares o el coche). */
    fun skipNext() {
        if (isFinishing) return
        if (queue.isEmpty()) {
            web?.evaluateJavascript("touched();flash('No hay más vídeos en la lista')", null)
            return
        }
        if (!ended) saveProgress(sync = true)
        playNext()
    }

    /** "Anterior" a mano: si el vídeo ya lleva un rato, al principio; si no, el que sonó antes (lo decide la página). */
    fun skipPrevious() {
        if (isFinishing) return
        web?.evaluateJavascript("touched();prev()", null)
    }

    /** Vuelve al vídeo que sonó antes de este; el de ahora queda el primero de la cola. Sin anteriores, al principio. */
    fun previous() {
        if (isFinishing) return
        val before = history.removeLastOrNull()
        if (before == null) {
            web?.evaluateJavascript("jumpTo(0)", null)
            return
        }
        if (!ended) saveProgress(sync = true)
        handler.removeCallbacks(playNextLater)
        nextPending = false
        queue.addFirst(item)
        switchTo(before, "Anterior")
    }

    /** Pone [next] en el mismo reproductor. */
    private fun switchTo(next: QueueItem, how: String) {
        if (kids) countKidsTime(stillPlaying = false)
        item = next
        vid = next.vid
        videoTitle = next.title
        ended = false
        lastDur = 0
        lastSaved = 0L
        val saved = Progresses.get(this, vid, kids, profile)
        lastPos = if (saved != null && saved.started) saved.pos else 0
        markWatched(this, vid, kids, profile)
        NewVideos.dismiss(this, vid, profile)
        if (!kids) History.of(profile).add(this, next.toVideo())
        if (keepPlaying) PlaybackService.start(this, next.title, next.channelName)
        // para que girar la pantalla o volver desde el aviso sigan con este vídeo y con lo que queda
        setIntent(
            Intent(intent)
                .putExtra(EXTRA_VID, next.vid)
                .putExtra(EXTRA_ITEM, queueJson.encodeToString(QueueItem.serializer(), next))
                .putExtra(EXTRA_TITLE, next.title)
                .putExtra(EXTRA_CHANNEL, next.channelName)
                .putExtra(EXTRA_STATS, next.stats)
                .putExtra(EXTRA_DESCRIPTION, "")
                .putExtra(EXTRA_START, -1)
                .putExtra(EXTRA_QUEUE, queueJson.encodeToString(ListSerializer(QueueItem.serializer()), queue.toList()))
                .putExtra(EXTRA_HISTORY, queueJson.encodeToString(ListSerializer(QueueItem.serializer()), history.toList())),
        )
        web?.evaluateJavascript(
            "loadNext(${js(next.vid)}, ${js(next.title)}, ${js(next.channelName)}, ${js(next.stats)}, $lastPos, ${queue.isNotEmpty()})",
            null,
        )
        loadSegments(vid)
        Log.i("MisCanales", "$how: $vid (quedan ${queue.size})")
        handler.removeCallbacks(simulateEnd)
        simulateEndLater()
    }

    private fun List<List<Double>>.toJson(): String =
        joinToString(",", "[", "]") { (from, to) -> "[$from,$to]" }

    /** Guarda por dónde vas; con [sync], también en Home Assistant. */
    private fun saveProgress(sync: Boolean) {
        if (lastDur <= 0) return
        val progress = Progress(lastPos, lastDur, System.currentTimeMillis())
        Progresses.put(this, mapOf(vid to progress), kids, profile)
        lastSaved = progress.at
        if (sync && !kids) ProgressSync.push(this, vid, videoTitle, progress, profile)
    }

    /** Cada pocos segundos, mientras suena. */
    fun onProgress(time: Double, duration: Double) {
        lastPos = time.toInt()
        lastDur = duration.toInt()
        if (System.currentTimeMillis() - lastSaved > 15_000) saveProgress(sync = false)
        if (kids) countKidsTime(stillPlaying = true)
    }

    /**
     * Suma al día de los niños lo que ha sonado desde la última vez y, si se ha acabado su tiempo,
     * para el vídeo y vuelve a la lista (allí sale el aviso y el botón de pedir más con el PIN).
     */
    private fun countKidsTime(stillPlaying: Boolean) {
        val now = System.currentTimeMillis()
        if (playingSince > 0) KidsTime.add(this, ((now - playingSince) / 1000).toInt())
        playingSince = if (stillPlaying) now else 0L
        val left = KidsTime.remaining(this, kidsLimit) ?: return
        if (left <= 0 && !isFinishing) {
            web?.evaluateJavascript("pause()", null)
            Toast.makeText(this, "Se acabó el tiempo de hoy", Toast.LENGTH_LONG).show()
            saveProgress(sync = false)
            finish()
        }
    }

    /** En vertical, con las barras, como en YouTube; en horizontal, a pantalla completa. */
    private fun showBars(orientation: Int) {
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (orientation == Configuration.ORIENTATION_PORTRAIT) {
                show(WindowInsetsCompat.Type.systemBars())
            } else {
                hide(WindowInsetsCompat.Type.systemBars())
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!tv && !isInPictureInPictureMode) showBars(newConfig.orientation)
    }

    private fun pipParams(): PictureInPictureParams = PictureInPictureParams.Builder()
        .setAspectRatio(Rational(16, 9))
        .apply { if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) setAutoEnterEnabled(true) }
        .build()

    // antes de Android 12 la ventana flotante no se abre sola
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // al salir con Home de la app de los mayores, al volver pide el PIN (si así está puesto)
        if (!kids) AppLock.leaving()
        if (!tv && !kids && Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            runCatching { enterPictureInPictureMode(pipParams()) }
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        // en la ventana flotante, sin los botones de anterior y siguiente
        web?.evaluateJavascript("setPip($isInPictureInPictureMode)", null)
        // cerrar la ventana flotante (deslizándola fuera) para el vídeo
        if (!isInPictureInPictureMode && lifecycle.currentState == Lifecycle.State.CREATED) finish()
    }

    // al tocar el aviso: si es el mismo vídeo, se vuelve a él; si es otro, se carga
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val newVid = intent.getStringExtra(EXTRA_VID)
        if (newVid != null && newVid != vid) {
            setIntent(intent)
            recreate()
        } else if (newVid == vid && intent.getIntExtra(EXTRA_START, -1) >= 0) {
            // el mismo vídeo, mandado otra vez desde el móvil: al momento en que va allí
            web?.evaluateJavascript("jumpTo(${intent.getIntExtra(EXTRA_START, 0)})", null)
        }
    }

    /** "Ver en la tele": se para aquí y se manda a la tele por Home Assistant, desde este momento. */
    fun sendToTv(start: Int) {
        val config = readHaConfig(this, profile) ?: return
        lastPos = start
        saveProgress(sync = true)
        Tele.sendAndTell(this, config, vid, start, profile) { tv -> saveHaConfig(this, config.copy(tv = tv)) }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(
        title: String,
        channel: String,
        subtitles: Boolean,
        tv: Boolean,
        stats: String,
        description: String,
        start: Int,
        cast: Boolean,
        minimizable: Boolean = !tv && !kids,
        skippable: Boolean = !tv && !kids,
    ): WebView = (if (keepPlaying) AlwaysVisibleWebView(this) else WebView(this)).apply {
        // las teclas del mando las lleva la actividad, no la página
        isFocusable = false
        isFocusableInTouchMode = false
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        // En la tele, como el Chrome de un PC: con el de una app Android, YouTube da su reproductor
        // de móvil, que no pasa de poca calidad aunque la pantalla sea grande.
        // Prueba (dic 2026): en la tele, el reproductor tal cual, sin hacerse pasar por un PC, para ver si
        // así deja de atascarse a los pocos fotogramas (error 5) en el Fire con la WebView 138.
        if (tv && TV_DESKTOP) settings.userAgentString = DESKTOP_UA
        settings.mediaPlaybackRequiresUserGesture = false
        webChromeClient = WebChromeClient()
        addJavascriptInterface(PlayerBridge(this@PlayerActivity), "Android")
        // El reproductor de YouTube se para solo cuando la página deja de verse (pantalla apagada).
        // Para seguir sonando, a la página de YouTube se le dice que siempre está a la vista.
        if (this@PlayerActivity.keepPlaying && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(this, KEEP_VISIBLE, setOf("https://www.youtube.com"))
        }
        // El idioma del audio (en el móvil; en la tele va con lo de abajo): dentro del reproductor de YouTube
        if (!tv && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(this, audioScript(), setOf("https://www.youtube.com"))
        }
        // En la tele, para que YouTube ofrezca más de 720p, a su reproductor se le cuenta que está en
        // el Chrome de un PC (también en las pistas que da el navegador, no solo en el nombre), que
        // puede con 1080p o más con soltura (la WebView del Fire TV dice que no aunque pueda) y el
        // tamaño real de la pantalla (dice ser de 960×540 con escala ×4). La WebView del Fire TV no
        // sabe meter scripts al empezar una página, así que la app pide ella la del reproductor.
        if (tv || kids) webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                if (tv && patchEmbed && EmbedPatch.isEmbed(request)) {
                    EmbedPatch.fetch(request, DESKTOP_UA, "$ORIGIN/", QUALITY_CAP + HIDE_BRIDGE + DESKTOP_HINTS + SMOOTH_DECODING + REAL_SCREEN + HFR_FIX + ONLY_H264 + audioScript())
                } else {
                    null
                }

            // en Kids, nada de salir a YouTube: los enlaces del reproductor (el logo, el título) no hacen nada
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = kids
        }
        // YouTube solo reproduce vídeos insertados si sabe quién los inserta (si no, da el error 153).
        // La página se presenta como https://es.miscanales, el ID de la app.
        loadDataWithBaseURL("$ORIGIN/", playerHtml(vid, title, channel, subtitles, tv, stats, description, start, cast, minimizable, skippable, queue.isNotEmpty()), "text/html", "utf-8", null)
        reloadPlayer = {
            loadDataWithBaseURL("$ORIGIN/", playerHtml(this@PlayerActivity.vid, title, channel, subtitles, tv, stats, description, lastPos, cast, minimizable, skippable, queue.isNotEmpty()), "text/html", "utf-8", null)
        }
        web = this
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (nextPending && event.keyCode in listOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER)) {
            if (event.action == KeyEvent.ACTION_UP) playNext()
            return true
        }
        // los botones de avance y retroceso rápido del mando (y los de siguiente y anterior de un teclado
        // o unos auriculares): el siguiente vídeo de la lista y el anterior
        val skip = when (event.keyCode) {
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_NEXT -> 1
            KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> -1
            else -> 0
        }
        if (skip != 0) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                if (skip > 0) skipNext() else skipPrevious()
            }
            return true
        }
        val script = when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            -> "toggle()"
            KeyEvent.KEYCODE_MEDIA_PLAY -> "play()"
            KeyEvent.KEYCODE_MEDIA_PAUSE -> "pause()"
            KeyEvent.KEYCODE_DPAD_LEFT -> "seek(-10)"
            KeyEvent.KEYCODE_DPAD_RIGHT -> "seek(10)"
            // abajo (o el botón de subtítulos, si el mando lo tiene) los pone o los quita
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CAPTIONS -> "toggleSubs()"
            // arriba enseña el panel y, si ya se veía, cambia el idioma del audio (si el vídeo trae varios)
            KeyEvent.KEYCODE_DPAD_UP -> "upKey()"
            KeyEvent.KEYCODE_MEDIA_AUDIO_TRACK -> "audioToggle()"
            // Atrás, Home, volumen…: lo normal
            else -> return super.dispatchKeyEvent(event)
        }
        if (event.action == KeyEvent.ACTION_DOWN) web?.evaluateJavascript("touched();$script", null)
        return true
    }

    // en el móvil: al tocar la pantalla salen (o se quitan) los botones de anterior y siguiente,
    // a los lados de la pausa de YouTube. Los toques van dentro del reproductor de YouTube, y la
    // página no los ve: los ve la actividad.
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (!tv && !kids && event.actionMasked == MotionEvent.ACTION_DOWN && !isInPictureInPictureMode) {
            web?.evaluateJavascript("tapped()", null)
        }
        return super.dispatchTouchEvent(event)
    }

    fun onEnded() {
        if (ended || nextPending) return
        // visto entero: la próxima vez empieza desde el principio, y la barra sale llena
        if (lastDur > 0) lastPos = lastDur
        saveProgress(sync = true)
        ended = true
        if (isFinishing) return
        if (autoNext && queue.isNotEmpty()) announceNext() else finish()
    }

    /** El estado del reproductor de YouTube: 1 en marcha, 2 en pausa, 3 cargando. */
    fun onPlayerState(code: Int) {
        if (kids) countKidsTime(stillPlaying = code == 1)
        when (code) {
            1, 3 -> PlaybackService.setPlaying(true)
            2 -> PlaybackService.setPlaying(false)
        }
    }

    /** El script del idioma del audio, con el ajuste de si se prefiere el español. */
    private fun audioScript() = "window.__mcEs = $spanishAudio;" + AUDIO_TRACKS

    /** Lo que dice el reproductor de las pistas de audio del vídeo (para los registros de las pruebas). */
    fun onAudio(text: String) {
        Log.i("MisCanales", "Audio: $text")
    }

    /** Se han puesto o quitado los subtítulos con el mando: se queda así para los siguientes vídeos. */
    fun onCaptions(on: Boolean) {
        saveSubtitles(this, on, profile)
    }

    /** El vídeo no se puede ver insertado (lo ha prohibido su autor, por ejemplo): a la app de YouTube. */
    fun onPlayerError(code: Int) {
        if (isFinishing) return
        Log.i("MisCanales", "Reproductor: error $code" + if (tv && patchEmbed) " (se prueba sin retocar la página)" else "")
        // en la tele, si YouTube no acepta la página retocada, otra vez con la suya tal cual (como en el móvil)
        if (tv && patchEmbed && reloadPlayer != null) {
            // un intento más, con los retoques (solo H.264); si vuelve a fallar, ya sin ellos
            if (retried) patchEmbed = false else retried = true
            // desde donde iba; y los patrocinios otra vez, que la página nueva empieza sin ellos
            reloadPlayer?.invoke()
            val again = vid
            web?.postDelayed({ if (vid == again) loadSegments(again) }, 3000)
            return
        }
        if (testPrefs?.getBoolean("test_ignore_errors", false) == true) return
        if (kids) {
            // en Kids no se sale a la app de YouTube: se avisa y se vuelve a la lista
            Toast.makeText(this, "Este vídeo no se puede ver aquí (error $code)", Toast.LENGTH_LONG).show()
        } else {
            Toast.makeText(this, "Este vídeo no se puede ver aquí (error $code). Lo abro en YouTube.", Toast.LENGTH_LONG).show()
            playOnYouTube(vid)
        }
        finish()
    }

    override fun onStop() {
        if (!ended) saveProgress(sync = true)
        if (kids) countKidsTime(stillPlaying = false)
        // En la tele (o en el móvil sin el ajuste) Home o apagar la pantalla lo paran.
        // En el móvil con el ajuste sigue sonando; y en la ventana flotante la actividad no llega a pararse.
        if (!keepPlaying) {
            web?.evaluateJavascript("pause()", null)
            web?.onPause()
        }
        super.onStop()
    }

    override fun onStart() {
        super.onStart()
        web?.onResume()
    }

    override fun onDestroy() {
        handler.removeCallbacks(playNextLater)
        handler.removeCallbacks(simulateEnd)
        scope.cancel()
        if (keepPlaying) PlaybackService.stop(this)
        if (current === this) current = null
        web?.destroy()
        web = null
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_VID = "vid"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_CHANNEL = "channel"
        private const val EXTRA_SUBTITLES = "subtitles"
        private const val EXTRA_BACKGROUND = "background"
        private const val EXTRA_STATS = "stats"
        private const val EXTRA_SPONSORBLOCK = "sponsorblock"
        private const val EXTRA_DESCRIPTION = "description"
        private const val EXTRA_START = "start"
        private const val EXTRA_KIDS = "kids"
        private const val EXTRA_PROFILE = "profile"
        private const val EXTRA_QUEUE = "queue"
        private const val EXTRA_HISTORY = "history"
        private const val EXTRA_ITEM = "item"
        private const val EXTRA_AUTONEXT = "autoNext"
        private const val NEXT_SECONDS = 6
        private const val MAX_QUEUE = 60
        private val queueJson = Json { ignoreUnknownKeys = true }
        private const val EXTRA_KIDS_LIMIT = "kidsLimit"
        private const val ORIGIN = "https://es.miscanales"
        /** Si en la tele se hace pasar por el Chrome de un PC (para más calidad). Apagado mientras se prueba. */
        private const val TV_DESKTOP = false

        private const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        // Se ejecuta al empezar a cargar la página de YouTube (dentro del reproductor insertado):
        // la página siempre "se ve", y no se entera de que se ha apagado la pantalla.
        private const val KEEP_VISIBLE = """
            (function () {
              try {
                Object.defineProperty(document, 'visibilityState', { configurable: true, get: function () { return 'visible'; } });
                Object.defineProperty(document, 'hidden', { configurable: true, get: function () { return false; } });
                Object.defineProperty(document, 'webkitVisibilityState', { configurable: true, get: function () { return 'visible'; } });
                Object.defineProperty(document, 'webkitHidden', { configurable: true, get: function () { return false; } });
              } catch (e) {}
              var stop = function (e) { e.stopImmediatePropagation(); };
              ['visibilitychange', 'webkitvisibilitychange', 'pagehide', 'freeze'].forEach(function (type) {
                window.addEventListener(type, stop, true);
                document.addEventListener(type, stop, true);
              });
            })();
        """

        // Solo H.264. Desde diciembre de 2026, en el Fire del comedor, los vídeos en VP9/AV1 dan el error 5 al
        // empezar a medias o al saltar (seguir viendo, patrocinios, ◀ ▶). H.264 es el que mejor descodifica el
        // Fire (hasta 1080p): se le dice a YouTube que los otros no se pueden.
        private const val ONLY_H264 = """
            (function () {
              var bad = /vp0?9|av01|av1/i;
              var wrap = function (obj, name) {
                if (!obj || !obj[name]) return;
                var original = obj[name].bind(obj);
                obj[name] = function (type) { return bad.test(type || '') ? false : original(type); };
              };
              if (window.MediaSource) wrap(MediaSource, 'isTypeSupported');
              if (window.ManagedMediaSource) wrap(ManagedMediaSource, 'isTypeSupported');
              var canPlay = HTMLMediaElement.prototype.canPlayType;
              HTMLMediaElement.prototype.canPlayType = function (type) { return bad.test(type || '') ? '' : canPlay.call(this, type); };
              var mc = navigator.mediaCapabilities;
              if (mc && mc.decodingInfo) {
                var info = mc.decodingInfo.bind(mc);
                mc.decodingInfo = function (config) {
                  var type = config && config.video && config.video.contentType || '';
                  if (bad.test(type)) return Promise.resolve({ supported: false, smooth: false, powerEfficient: false, configuration: config });
                  return info(config);
                };
              }
            })();
        """

        private const val SMOOTH_DECODING = """
            (function () {
              var mc = navigator.mediaCapabilities;
              if (!mc || !mc.decodingInfo) return;
              var original = mc.decodingInfo.bind(mc);
              var yes = function (result, config) {
                return { supported: true, smooth: true, powerEfficient: true,
                         keySystemAccess: result.keySystemAccess || null, configuration: result.configuration || config };
              };
              mc.decodingInfo = function (config) {
                var cv = config && config.video, max = window.__mcMax || 100000;
                if (cv && cv.width && cv.height && Math.min(cv.width, cv.height) > max) {
                  return Promise.resolve({ supported: false, smooth: false, powerEfficient: false, configuration: config });
                }
                return original(config).then(function (result) {
                  if (result && result.supported) return yes(result, config);
                  var v = config && config.video;
                  if (!v || !(v.framerate > 30)) return result;
                  var slower = JSON.parse(JSON.stringify(config));
                  slower.video.framerate = 30;
                  return original(slower).then(function (r30) {
                    if (!r30 || !r30.supported) return result;
                    return yes(r30, config);
                  });
                });
              };
            })();
        """

        // La WebView del Fire TV dice que no puede con los formatos de 60 imágenes por segundo cuando
        // YouTube pregunta con detalles (resolución, fps…), aunque sí puede con el formato en sí, y
        // YouTube los quita todos (y en muchos vídeos, de 1080p para arriba solo hay a 60).
        // Se contesta como el Chrome de un PC: mirando solo el formato. Se apunta qué se ha corregido.
        private const val HFR_FIX = """
            (function () {
              function base(t) {
                var parts = String(t).split(';'), out = [parts[0].trim()];
                for (var i = 1; i < parts.length; i++) {
                  var p = parts[i].trim();
                  if (/^codecs\s*=/i.test(p)) out.push(p);
                }
                return out.join('; ');
              }
              function tooBig(t) {
                var w = /width=(\d+)/.exec(t), h = /height=(\d+)/.exec(t);
                return !!(w && h && Math.min(+w[1], +h[1]) > (window.__mcMax || 100000));
              }
              ['MediaSource', 'ManagedMediaSource', 'WebKitMediaSource'].forEach(function (name) {
                var MS = window[name];
                if (!MS || !MS.isTypeSupported) return;
                var original = MS.isTypeSupported.bind(MS);
                MS.isTypeSupported = function (t) {
                  if (tooBig(String(t))) return false;
                  if (original(t)) return true;
                  var b = base(t);
                  return b != String(t) && original(b);
                };
              });
              var canPlay = HTMLMediaElement.prototype.canPlayType;
              HTMLMediaElement.prototype.canPlayType = function (t) {
                if (tooBig(String(t))) return '';
                var r = canPlay.call(this, t);
                if (r) return r;
                var b = base(t);
                if (b != String(t)) {
                  var r2 = canPlay.call(this, b);
                  if (r2) return r2;
                }
                return r;
              };
            })();
        """

        private const val DESKTOP_HINTS = """
            (function () {
              var brands = [{ brand: 'Chromium', version: '131' }, { brand: 'Google Chrome', version: '131' },
                            { brand: 'Not_A Brand', version: '24' }];
              var full = brands.map(function (b) { return { brand: b.brand, version: b.version + '.0.0.0' }; });
              var high = { architecture: 'x86', bitness: '64', brands: brands, fullVersionList: full, mobile: false,
                           model: '', platform: 'Windows', platformVersion: '15.0.0', uaFullVersion: '131.0.0.0',
                           wow64: false, formFactors: ['Desktop'] };
              var data = { brands: brands, mobile: false, platform: 'Windows',
                           getHighEntropyValues: function () { return Promise.resolve(high); },
                           toJSON: function () { return { brands: brands, mobile: false, platform: 'Windows' }; } };
              var get = function (v) { return { configurable: true, get: function () { return v; } }; };
              try { Object.defineProperty(Navigator.prototype, 'userAgentData', get(data)); } catch (e) {}
              try { Object.defineProperty(Navigator.prototype, 'platform', get('Win32')); } catch (e) {}
            })();
        """

        // El puente con la app (window.Android) aparece también dentro del reproductor de YouTube y
        // delata una WebView: ahí se quita.
        private const val HIDE_BRIDGE = """
            (function () { try { delete window.Android; } catch (e) {} })();
        """

        // El idioma del audio. Algunos vídeos traen doblajes (MrBeast, por ejemplo) y el reproductor
        // insertado pone el original: aquí, dentro del reproductor de YouTube, se mira qué pistas hay,
        // se pone la de español si se prefiere (window.__mcEs) y se cuenta a la página de la app cuáles
        // hay y cuál suena. La página pide cambiar de una a otra con un mensaje (mcAudioToggle).
        // Usa funciones internas del reproductor (no las oficiales): si YouTube las cambia, no hace nada.
        private const val AUDIO_TRACKS = """
            (function () {
              if (window.top === window) return;
              var prefer = !!window.__mcEs;
              // de cada pista: su código (es.3, en-US.4…), su nombre y si es la original
              function info(t) {
                var r = { id: '', name: '', orig: false, es: false };
                if (!t || typeof t != 'object') return r;
                var objs = [t];
                for (var k in t) { try { if (t[k] && typeof t[k] == 'object') objs.push(t[k]); } catch (e) {} }
                for (var i = 0; i < objs.length; i++) {
                  try {
                    var o = objs[i];
                    if (o.isOriginalTrack === true) r.orig = true;
                    var n = typeof o.displayName == 'string' ? o.displayName : (typeof o.name == 'string' ? o.name : '');
                    if (n && !r.name) { r.name = n; if (typeof o.id == 'string') r.id = o.id; }
                  } catch (e) {}
                }
                try { if (!r.id && typeof t.id == 'string') r.id = t.id; } catch (e) {}
                r.es = /^es([-._]|$)/i.test(r.id) || /^(español|spanish)/i.test(r.name);
                if (/original/i.test(r.name)) r.orig = true;
                return r;
              }
              function tracks(p) { try { return p.getAvailableAudioTracks() || []; } catch (e) { return []; } }
              function infos(list) { var out = []; for (var i = 0; i < list.length; i++) out.push(info(list[i])); return out; }
              function current(p, all) {
                var c; try { c = info(p.getAudioTrack()); } catch (e) { return -1; }
                for (var i = 0; i < all.length; i++) if (all[i].id == c.id && all[i].name == c.name) return i;
                return -1;
              }
              // la de español (la de España, si hay varias)
              function spanish(all) {
                var best = -1;
                for (var i = 0; i < all.length; i++) {
                  if (!all[i].es) continue;
                  if (best < 0 || /españa|spain|^es-es/i.test(all[i].name + ' ' + all[i].id)) best = i;
                }
                return best;
              }
              function original(all) {
                for (var i = 0; i < all.length; i++) if (all[i].orig) return i;
                for (var j = 0; j < all.length; j++) if (!all[j].es) return j;
                return -1;
              }
              var video = '', decided = false, sent = '';
              function tell(msg) { if (msg != sent) { sent = msg; parent.postMessage(msg, '*'); } }
              setInterval(function () {
                var p = document.getElementById('movie_player');
                if (!p) return;
                if (typeof p.getAvailableAudioTracks != 'function') { tell(JSON.stringify({ mcAudio: { api: false } })); return; }
                var vid = ''; try { vid = (p.getVideoData() || {}).video_id || ''; } catch (e) {}
                if (vid != video) { video = vid; decided = false; }
                var list = tracks(p), all = infos(list);
                var playing = false; try { playing = p.getPlayerState() == 1; } catch (e) {}
                // una vez por vídeo, cuando ya suena (antes, las pistas pueden ser aún las del anterior)
                if (!decided && playing && list.length >= 2) {
                  decided = true;
                  var cur = current(p, all), es = spanish(all);
                  if (prefer && es >= 0 && (cur < 0 || !all[cur].es)) { try { p.setAudioTrack(list[es]); } catch (e) {} }
                }
                tell(JSON.stringify({ mcAudio: { api: true, video: video, tracks: all, current: current(p, all) } }));
              }, 1000);
              // de español al original, o al revés (si no hay español, a la siguiente)
              window.addEventListener('message', function (e) {
                var d; try { d = typeof e.data == 'string' ? JSON.parse(e.data) : null; } catch (x) { return; }
                if (!d || !d.mcAudioToggle) return;
                var p = document.getElementById('movie_player');
                if (!p || typeof p.getAvailableAudioTracks != 'function') return;
                var list = tracks(p), all = infos(list);
                if (list.length < 2) return;
                var cur = current(p, all);
                var to = cur >= 0 && all[cur].es ? original(all) : spanish(all);
                if (to < 0 || to == cur) to = (cur + 1) % list.length;
                decided = true;
                try { p.setAudioTrack(list[to]); } catch (x) {}
              });
            })();
        """

        /**
         * Lo más alto que se deja reproducir en la tele (en líneas, el lado corto del vídeo). Con 2160p60
         * el Fire TV va a saltos, y con 1440p alguna vez se cortaba (el Stick o la wifi no daban abasto):
         * los formatos más altos se contestan como no compatibles.
         */
        private const val MAX_LINES = 1080
        private const val QUALITY_CAP = "window.__mcMax = $MAX_LINES;"

        private const val REAL_SCREEN = """
            (function () {
              var k = window.devicePixelRatio || 1;
              if (k <= 1) return;
              var w = Math.round(screen.width * k), h = Math.round(screen.height * k);
              var max = window.__mcMax || 100000;
              if (Math.min(w, h) > max) { var f = max / Math.min(w, h); w = Math.round(w * f); h = Math.round(h * f); }
              ['width', 'availWidth'].forEach(function (p) {
                try { Object.defineProperty(screen, p, { configurable: true, get: function () { return w; } }); } catch (e) {}
              });
              ['height', 'availHeight'].forEach(function (p) {
                try { Object.defineProperty(screen, p, { configurable: true, get: function () { return h; } }); } catch (e) {}
              });
            })();
        """

        /** El reproductor que está abierto, para los controles del aviso y de la pantalla de bloqueo. */
        @SuppressLint("StaticFieldLeak")
        private var current: PlayerActivity? = null

        fun start(
            context: Context,
            video: Video,
            subtitles: Boolean,
            background: Boolean,
            sponsorBlock: Boolean,
            startAt: Int = -1,
            kids: Boolean = false,
            kidsLimit: Int = 0,
            queue: List<Video> = emptyList(),
            autoNext: Boolean = false,
            profile: Profile = Profile.Main,
        ) {
            val next = queue.take(MAX_QUEUE).map { it.toQueueItem() }
            context.startActivity(
                Intent(context, PlayerActivity::class.java)
                    // ir al reproductor no cuenta como salir de la app (para "Pedir PIN al abrir")
                    .addFlags(Intent.FLAG_ACTIVITY_NO_USER_ACTION)
                    .putExtra(EXTRA_START, startAt)
                    .putExtra(EXTRA_AUTONEXT, autoNext)
                    .putExtra(EXTRA_QUEUE, queueJson.encodeToString(ListSerializer(QueueItem.serializer()), next))
                    .putExtra(EXTRA_KIDS, kids)
                    .putExtra(EXTRA_PROFILE, profile.key)
                    .putExtra(EXTRA_KIDS_LIMIT, kidsLimit)
                    .putExtra(EXTRA_VID, video.vid)
                    .putExtra(EXTRA_ITEM, queueJson.encodeToString(QueueItem.serializer(), video.toQueueItem()))
                    .putExtra(EXTRA_TITLE, video.title)
                    .putExtra(EXTRA_CHANNEL, video.channelName)
                    .putExtra(EXTRA_SUBTITLES, subtitles)
                    .putExtra(EXTRA_BACKGROUND, background)
                    .putExtra(EXTRA_STATS, video.stats())
                    .putExtra(EXTRA_SPONSORBLOCK, sponsorBlock)
                    .putExtra(EXTRA_DESCRIPTION, video.description),
            )
        }

        /** Ejecuta [script] ("play()", "pause()", "toggle()") en el reproductor abierto. */
        fun control(script: String) {
            current?.web?.evaluateJavascript(script, null)
        }

        /** Siguiente o anterior, desde el aviso, la pantalla de bloqueo, los auriculares o el coche. */
        fun skip(next: Boolean) {
            val player = current ?: return
            player.runOnUiThread { if (next) player.skipNext() else player.skipPrevious() }
        }

        /** Para volver al reproductor abierto desde el aviso, sin abrir otro. */
        fun reopenIntent(context: Context): Intent =
            (current?.intent?.let { Intent(it) } ?: Intent(context, MainActivity::class.java))
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)

        /** Un texto como cadena de JavaScript, sin que pueda cerrar la etiqueta <script>. */
        private fun js(text: String) = JsonPrimitive(text).toString().replace("</", "<\\/")

        private fun playerHtml(
            vid: String,
            title: String,
            channel: String,
            subtitles: Boolean,
            tv: Boolean,
            stats: String,
            description: String,
            start: Int,
            cast: Boolean,
            minimizable: Boolean,
            skippable: Boolean,
            hasNext: Boolean,
        ) = """
            <!DOCTYPE html>
            <html><head>
            <meta charset="utf-8">
            <meta name="viewport" content="width=device-width, initial-scale=1">
            <style>
              html, body { margin: 0; width: 100%; height: 100%; background: #000; overflow: hidden;
                           font-family: sans-serif; color: #fff; }
              #wrap { position: absolute; top: 0; left: 0; width: 100%; height: 100%; transform-origin: 0 0; }
              .panel { position: absolute; left: 0; right: 0; padding: 32px 48px; z-index: 2;
                       pointer-events: none; transition: opacity .4s; }
              .hidden { opacity: 0; }
              #top { top: 0; padding-bottom: 56px; background: linear-gradient(rgba(0,0,0,.85), rgba(0,0,0,0)); }
              #bottom { bottom: 0; padding-top: 56px; background: linear-gradient(rgba(0,0,0,0), rgba(0,0,0,.85)); }
              #title { font-size: 22px; font-weight: bold; line-height: 1.3; }
              #channel { font-size: 15px; color: #aaa; margin-top: 4px; }
              #bar { height: 5px; border-radius: 3px; background: rgba(255,255,255,.3); overflow: hidden; }
              #fill { height: 100%; width: 0; background: #ff0033; }
              #row { display: flex; margin-top: 10px; font-size: 15px; }
              #hint { margin-left: auto; font-size: 13px; color: #aaa; }
              /* los avisos cortos (subtítulos, patrocinio saltado), en la tele y en el móvil */
              #toast { position: absolute; top: 24px; right: 24px; z-index: 3; padding: 8px 14px; border-radius: 18px;
                       background: rgba(0,0,0,.75); font-size: 15px; pointer-events: none; transition: opacity .3s; }
              /* en el móvil en vertical: el vídeo arriba y debajo el título y la descripción */
              #info { display: none; }
              @media (orientation: portrait) {
                .phone #wrap { height: 56.25vw; }
                .phone #info { display: block; position: absolute; top: 56.25vw; left: 0; right: 0; bottom: 0;
                               overflow-y: auto; padding: 14px 16px 32px; box-sizing: border-box; background: #0f0f0f; }
              }
              #info h1 { font-size: 18px; line-height: 1.3; margin: 0 0 6px; }
              #info .sub { font-size: 13px; color: #aaa; }
              #totv { display: none; margin-top: 12px; padding: 8px 16px; border: 0; border-radius: 18px;
                      background: #272727; color: #fff; font-size: 14px; }
              #mini { display: none; margin: 12px 0 0 8px; padding: 8px 16px; border: 0; border-radius: 18px;
                      background: #272727; color: #fff; font-size: 14px; }
              #audiob { display: none; margin: 12px 0 0 8px; padding: 8px 16px; border: 0; border-radius: 18px;
                        background: #272727; color: #fff; font-size: 14px; }
              #audioline { display: none; margin-top: 6px; font-size: 14px; color: #ccc; }
              .tv #audioline { font-size: 18px; }
              /* en el móvil: anterior y siguiente, a los lados de la pausa, al tocar la pantalla */
              .skip { display: none; position: absolute; top: 50%; width: 56px; height: 56px; margin: -28px 0 0 -28px;
                      padding: 0; border: 0; border-radius: 50%; background: rgba(0,0,0,.5); z-index: 3; }
              .skip svg { width: 32px; height: 32px; fill: #fff; vertical-align: middle; }
              #prevb { left: calc(50% - min(150px, 30vw)); }
              #nextb { left: calc(50% + min(150px, 30vw)); }
              /* reproducción continua: el siguiente vídeo */
              #next { display: none; position: absolute; right: 24px; bottom: 96px; z-index: 4; max-width: 460px;
                      padding: 16px 20px; border-radius: 14px; background: rgba(15,15,15,.92); }
              #next .label { font-size: 13px; color: #aaa; }
              #nexttitle { font-size: 18px; font-weight: bold; margin: 4px 0 8px; line-height: 1.3; }
              #nextcount { font-size: 14px; color: #ddd; }
              #next button { margin: 12px 8px 0 0; padding: 8px 16px; border: 0; border-radius: 18px; background: #272727;
                             color: #fff; font-size: 14px; }
              @media (orientation: portrait) { .phone #next { left: 16px; right: 16px; top: calc(56.25vw + 12px); bottom: auto; } }
              #info .desc { white-space: pre-wrap; font-size: 14px; line-height: 1.45; color: #ddd; margin-top: 16px;
                            overflow-wrap: anywhere; }
              /* en la tele, letra más grande: se lee a unos metros */
              .tv #title { font-size: 26px; }
              .tv #channel, .tv #row { font-size: 18px; }
              .tv #hint { font-size: 16px; color: #ccc; }
              .tv #toast { font-size: 18px; }
              .tv #next { max-width: 560px; }
              .tv #next .label { font-size: 16px; }
              .tv #nexttitle { font-size: 22px; }
              .tv #nextcount { font-size: 17px; }
            </style>
            </head><body>
            <div id="wrap"><div id="p"></div>
              <button id="prevb" class="skip" ontouchstart="own()" onclick="own(); prev()"><svg viewBox="0 0 24 24"><path d="M6 6h2v12H6zm3.5 6 8.5 6V6z"/></svg></button>
              <button id="nextb" class="skip" ontouchstart="own()" onclick="own(); Android.next()"><svg viewBox="0 0 24 24"><path d="M6 18l8.5-6L6 6v12zM16 6v12h2V6h-2z"/></svg></button>
            </div>
            <div id="toast" class="hidden"></div>
            <div id="info"><h1 id="ititle"></h1><div class="sub" id="ichannel"></div><div class="sub" id="istats"></div>
              <button id="totv" onclick="toTv()">📺 Ver en la tele</button><button id="mini" onclick="Android.minimize()">⌄ Minimizar</button><button id="audiob" onclick="audioToggle()"></button>
              <div class="desc" id="idesc"></div></div>
            <div id="next"><div class="label">Siguiente</div><div id="nexttitle"></div><div id="nextcount"></div>
              <div id="nextbuttons"><button onclick="Android.playNext()">Ver ya</button><button onclick="Android.cancelNext()">Cancelar</button></div></div>
            <div id="top" class="panel"><div id="title"></div><div id="channel"></div><div id="audioline"></div></div>
            <div id="bottom" class="panel">
              <div id="bar"><div id="fill"></div></div>
              <div id="row"><span id="time"></span><span id="status"></span>
                <span id="hint">OK: pausa &nbsp; ◀ ▶: 10 s &nbsp; ◀◀ ▶▶: anterior y siguiente &nbsp; ▼: subtítulos</span></div>
            </div>
            <script>
            document.getElementById('title').textContent = ${js(title)};
            document.getElementById('channel').textContent = ${js(channel)};
            var player = null, started = false, lastKey = Date.now(), prevKey = 0;
            var subs = $subtitles, subsDone = false, note = '', noteUntil = 0;
            // en el móvil: los controles táctiles de YouTube, sin el panel del mando
            var tv = $tv;
            if (tv) document.body.className = 'tv';
            if (!tv) {
              document.getElementById('top').style.display = 'none';
              document.getElementById('bottom').style.display = 'none';
              document.body.className = 'phone';
              document.getElementById('ititle').textContent = ${js(title)};
              document.getElementById('ichannel').textContent = ${js(channel)};
              document.getElementById('istats').textContent = ${js(stats)};
              document.getElementById('idesc').textContent = ${js(description)};
              if ($cast) document.getElementById('totv').style.display = 'inline-block';
              if ($minimizable) document.getElementById('mini').style.display = 'inline-block';
            }
            // anterior y siguiente en el móvil: salen al tocar la pantalla (y se quitan al tocarla otra vez o
            // a los pocos segundos), como los controles de YouTube; en pausa se quedan
            var skippable = $skippable, hasNext = $hasNext, skipUntil = 0, ownTouch = 0, pip = false;
            function setPip(v) { pip = v; update(); }
            function own() { ownTouch = Date.now(); skipUntil = Date.now() + 3500; }
            function tapped() {
              // (un momento después: si el toque era en uno de estos botones, no se quitan)
              setTimeout(function () {
                if (Date.now() - ownTouch < 700 || Date.now() >= skipUntil) skipUntil = Date.now() + 3500; else skipUntil = 0;
                update();
              }, 80);
            }
            // anterior: si el vídeo lleva un rato, al principio; si no, el que sonó antes
            function prev() {
              if (ready() && (player.getCurrentTime() || 0) > 5) player.seekTo(0, true); else Android.previous();
            }
            // reproducción continua: el aviso del siguiente (en la tele, OK lo pone ya y Atrás sale)
            var nextTimer = null;
            function showNext(title, seconds, isTv) {
              document.getElementById('nexttitle').textContent = title;
              document.getElementById('nextbuttons').style.display = isTv ? 'none' : 'block';
              var left = seconds;
              var count = function () {
                document.getElementById('nextcount').textContent =
                  'Empieza en ' + left + ' s' + (isTv ? '   ·   OK: ya   ·   Atrás: salir' : '');
                left = Math.max(0, left - 1);
              };
              count();
              clearInterval(nextTimer);
              nextTimer = setInterval(count, 1000);
              document.getElementById('next').style.display = 'block';
            }
            function hideNext() { clearInterval(nextTimer); document.getElementById('next').style.display = 'none'; }
            function loadNext(id, title, channel, stats, start, more) {
              hideNext();
              hasNext = more;
              // en la tele, el panel con el título del que entra
              lastKey = Date.now();
              document.getElementById('title').textContent = title;
              document.getElementById('channel').textContent = channel;
              document.getElementById('ititle').textContent = title;
              document.getElementById('ichannel').textContent = channel;
              document.getElementById('istats').textContent = stats;
              document.getElementById('idesc').textContent = '';
              segs = []; skipped = {}; subsDone = false; started = false;
              audio = null; showAudio();
              if (tv) startAt = start || 0;
              if (ready()) player.loadVideoById({ videoId: id, startSeconds: tv ? 0 : (start || 0) });
            }
            function toTv() {
              var t = ready() ? Math.floor(player.getCurrentTime() || 0) : 0;
              pause();
              Android.toTv(t);
            }
            // La tele dice tener menos píxeles de los que tiene (la mitad, en un Fire TV), y YouTube
            // elige la calidad por el tamaño del reproductor: se hace del tamaño real y se reduce para que quepa.
            (function () {
              var k = window.devicePixelRatio || 1;
              // en el móvil no: los controles táctiles se quedarían diminutos. Y desde diciembre de 2026
              // tampoco en la tele: la WebView nueva del Fire pinta el vídeo en una superficie aparte del
              // tamaño del reproductor, y agrandado salía de 7680×4320 (8K): se atascaba y daba el error 5.
              if (false && tv && k > 1) {
                var w = document.getElementById('wrap');
                w.style.width = (100 * k) + '%';
                w.style.height = (100 * k) + '%';
                w.style.transform = 'scale(' + (1 / k) + ')';
              }
            })();
            function onYouTubeIframeAPIReady() {
              player = new YT.Player('p', {
                width: '100%', height: '100%', videoId: '$vid',
                playerVars: { autoplay: 1, controls: tv ? 0 : 1, rel: 0, playsinline: 1, fs: 0, disablekb: 1,
                              iv_load_policy: 3, cc_load_policy: subs ? 1 : 0, cc_lang_pref: 'es', hl: 'es',
                              vq: 'hd1080', start: tv ? 0 : $start, origin: '$ORIGIN' },
                events: {
                  onReady: function (e) {
                    applySubs();
                    if (pending >= 0) { e.target.seekTo(pending, true); pending = -1; }
                    e.target.playVideo();
                  },
                  onStateChange: function (e) {
                    Android.state(e.data);
                    if (e.data == 0) Android.ended();
                    // al empezar, otra vez: YouTube a veces los pone por su cuenta
                    if (e.data == 1 && !subsDone) { subsDone = true; applySubs(); }
                    // en la tele, por donde ibas cuando ya suena (empezar a medias da el error 5 en el Fire)
                    if (e.data == 1 && startAt > 0) { var s = startAt; startAt = 0; e.target.seekTo(s, true); }
                    update();
                  },
                  onError: function (e) { Android.error(e.data); }
                }
              });
            }
            function ready() { return player && player.getPlayerState; }
            // ir a un segundo (el progreso de otro aparato); si aún no está listo, al estarlo
            var pending = -1;
            // en la tele: el segundo por el que seguir, en cuanto empiece a sonar desde el principio
            var startAt = tv ? $start : 0;
            function jumpTo(s) { if (ready()) player.seekTo(s, true); else pending = s; }
            // SponsorBlock: los tramos [inicio, fin] que se saltan, una vez cada uno
            var segs = [], skipped = {};
            function setSegments(s) { segs = s; skipped = {}; }
            function flash(text) { note = text; noteUntil = Date.now() + 2500; }
            function skipSponsors(t) {
              for (var i = 0; i < segs.length; i++) {
                if (!skipped[i] && t >= segs[i][0] && t < segs[i][1] - 0.5) {
                  skipped[i] = true;
                  player.seekTo(segs[i][1], true);
                  flash('Patrocinio saltado');
                }
              }
            }
            // el progreso, para seguir otro día donde lo dejaste
            setInterval(function () {
              if (ready() && player.getPlayerState() == 1) Android.progress(player.getCurrentTime() || 0, player.getDuration() || 0);
            }, 5000);
            function play() { if (ready()) player.playVideo(); }
            function pause() { if (ready()) player.pauseVideo(); }
            function toggle() { if (!ready()) return; if (player.getPlayerState() == 1) player.pauseVideo(); else player.playVideo(); }
            function seek(s) { if (ready()) player.seekTo(Math.max(0, player.getCurrentTime() + s), true); }
            function applySubs() {
              if (!ready()) return;
              try {
                if (subs) {
                  player.loadModule('captions');
                  // en español, si el vídeo los tiene
                  var list = player.getOption('captions', 'tracklist') || [];
                  for (var i = 0; i < list.length; i++) {
                    if (list[i].languageCode == 'es') { player.setOption('captions', 'track', list[i]); break; }
                  }
                } else {
                  player.setOption('captions', 'track', {});
                  player.unloadModule('captions');
                  player.unloadModule('cc');
                }
              } catch (err) {}
            }
            function toggleSubs() {
              subs = !subs;
              applySubs();
              Android.captions(subs);
              flash(subs ? 'Subtítulos: sí' : 'Subtítulos: no');
            }
            function touched() { prevKey = lastKey; lastKey = Date.now(); update(); }
            // El idioma del audio: lo que cuenta el reproductor de YouTube (ver AUDIO_TRACKS) y el botón
            // (en la tele, ▲ con el panel a la vista) que cambia del español al original y al revés.
            var audio = null;
            function multiAudio() { return !!(audio && audio.tracks && audio.tracks.length >= 2); }
            function audioName(t) {
              if (!t) return '';
              if (t.es) return 'Español';
              var lang = (t.name || '').replace(/original/i, '').split('(')[0].trim().toLowerCase();
              if (t.orig) return 'Original' + (lang ? ' (' + lang + ')' : '');
              return lang ? lang.charAt(0).toUpperCase() + lang.slice(1) : (t.id || 'Otro');
            }
            function audioLabel() { return multiAudio() && audio.current >= 0 ? audioName(audio.tracks[audio.current]) : ''; }
            function showAudio() {
              var label = audioLabel();
              var b = document.getElementById('audiob');
              b.style.display = !tv && multiAudio() ? 'inline-block' : 'none';
              b.textContent = '🔊 ' + (label || 'Audio');
              var line = document.getElementById('audioline');
              line.style.display = tv && multiAudio() ? 'block' : 'none';
              line.textContent = '🔊 Audio: ' + (label || '…') + '   ·   ▲: cambiar';
            }
            window.addEventListener('message', function (e) {
              var d; try { d = typeof e.data == 'string' ? JSON.parse(e.data) : null; } catch (x) { return; }
              if (!d || !d.mcAudio) return;
              var before = audioLabel();
              audio = d.mcAudio;
              var now = audioLabel();
              if (audio.api === false) Android.audio('el reproductor no deja elegir');
              else Android.audio((audio.tracks || []).map(function (t) { return t.name || t.id; }).join(', ') +
                                 (now ? ' → suena: ' + now : ''));
              // al empezar (si trae varios) y al cambiar, cuál suena
              if (now && before != now) flash('Audio: ' + now);
              showAudio();
            });
            function audioToggle() {
              if (!multiAudio() || !ready() || !player.getIframe) return;
              var f = player.getIframe();
              if (f && f.contentWindow) f.contentWindow.postMessage(JSON.stringify({ mcAudioToggle: 1 }), '*');
            }
            // ▲ en la tele: si el panel ya se veía, cambia el audio; si no, solo lo enseña
            function upKey() {
              var state = ready() ? player.getPlayerState() : -1;
              if (!started || state != 1 || Date.now() - prevKey < 4000) audioToggle();
            }
            function two(n) { return (n < 10 ? '0' : '') + n; }
            function quality(q) {
              return { tiny: '144p', small: '240p', medium: '360p', large: '480p', hd720: '720p', hd1080: '1080p',
                       hd1440: '1440p', hd2160: '4K', highres: '8K' }[q] || '';
            }
            function clock(s) {
              s = Math.max(0, Math.floor(s));
              var h = Math.floor(s / 3600), m = Math.floor(s % 3600 / 60), x = s % 60;
              return (h > 0 ? h + ':' + two(m) : m) + ':' + two(x);
            }
            function update() {
              var state = ready() ? player.getPlayerState() : -1;
              var t = ready() ? player.getCurrentTime() || 0 : 0;
              var d = ready() ? player.getDuration() || 0 : 0;
              if (state == 1) { started = true; skipSponsors(t); }
              document.getElementById('fill').style.width = (d > 0 ? Math.min(100, t / d * 100) : 0) + '%';
              // la calidad a la que está sonando de verdad, junto al tiempo
              var q = ready() && player.getPlaybackQuality ? quality(player.getPlaybackQuality()) : '';
              document.getElementById('time').textContent = d > 0 ? clock(t) + ' / ' + clock(d) + (q ? '   ·   ' + q : '') : '';
              var noting = Date.now() < noteUntil;
              var toast = document.getElementById('toast');
              toast.textContent = note;
              toast.className = noting ? '' : 'hidden';
              var msg = !started ? 'Cargando…' : (state == 2 ? 'En pausa' : '');
              document.getElementById('status').textContent = msg ? (d > 0 ? '   ·   ' : '') + msg : '';
              var skips = skippable && !pip && document.getElementById('next').style.display != 'block' &&
                          (Date.now() < skipUntil || state == 2);
              document.getElementById('prevb').style.display = skips ? 'block' : 'none';
              document.getElementById('nextb').style.display = skips && hasNext ? 'block' : 'none';
              var show = !started || state != 1 || Date.now() - lastKey < 4000;
              document.getElementById('top').className = show ? 'panel' : 'panel hidden';
              document.getElementById('bottom').className = show ? 'panel' : 'panel hidden';
            }
            setInterval(update, 250);
            </script>
            <script src="https://www.youtube.com/iframe_api"></script>
            </body></html>
        """.trimIndent()
    }
}

/** Lo que llama el JavaScript del reproductor. Llega en otro hilo, así que se pasa al principal. */
class PlayerBridge(private val activity: PlayerActivity) {
    @JavascriptInterface
    fun ended() = activity.runOnUiThread { activity.onEnded() }

    @JavascriptInterface
    fun state(code: Int) = activity.runOnUiThread { activity.onPlayerState(code) }

    @JavascriptInterface
    fun progress(time: Double, duration: Double) = activity.runOnUiThread { activity.onProgress(time, duration) }

    @JavascriptInterface
    fun error(code: Int) = activity.runOnUiThread { activity.onPlayerError(code) }

    @JavascriptInterface
    fun captions(on: Boolean) = activity.runOnUiThread { activity.onCaptions(on) }

    @JavascriptInterface
    fun audio(text: String) = activity.runOnUiThread { activity.onAudio(text) }

    @JavascriptInterface
    fun toTv(start: Int) = activity.runOnUiThread { activity.sendToTv(start) }

    @JavascriptInterface
    fun minimize() = activity.runOnUiThread { activity.minimize() }

    @JavascriptInterface
    fun playNext() = activity.runOnUiThread { activity.playNext() }

    @JavascriptInterface
    fun cancelNext() = activity.runOnUiThread { activity.cancelNext() }

    @JavascriptInterface
    fun next() = activity.runOnUiThread { activity.skipNext() }

    @JavascriptInterface
    fun previous() = activity.runOnUiThread { activity.previous() }
}

/**
 * Una WebView que no se da por oculta cuando se apaga la pantalla: si no, pausa el vídeo por su
 * cuenta. Al bloquear el móvil, Android avisa a la ventana con GONE (no con INVISIBLE), así que
 * se ignoran los dos. Solo se usa en el móvil con "Seguir sonando con la pantalla apagada".
 */
private class AlwaysVisibleWebView(context: Context) : WebView(context) {
    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(View.VISIBLE)
    }
}

/** Un vídeo de la cola de la reproducción continua: lo justo para enseñarlo y ponerlo. */
@kotlinx.serialization.Serializable
data class QueueItem(
    val vid: String,
    val title: String,
    val channelId: String = "",
    val channelName: String = "",
    val stats: String = "",
    // para el historial: el vídeo entero, menos la descripción
    val published: Long = 0,
    val views: Long? = null,
    val duration: String = "",
) {
    fun toVideo(): Video = Video(vid, title, channelId, channelName, published, views = views, duration = duration)
}

fun Video.toQueueItem(): QueueItem = QueueItem(vid, title, channelId, channelName, stats(), published, views, duration)

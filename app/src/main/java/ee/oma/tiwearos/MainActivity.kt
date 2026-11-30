package ee.oma.tiwearos

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs

private const val PREFS_NAME = "tiwearos_prefs"
private const val KEY_SERVER_URL = "server_url"
private const val DEFAULT_URL = "http://163.192.206.65:8085"

enum class AppState { IDLE, RECORDING, THINKING, RESULT }

class MainActivity : ComponentActivity() {

    private val prefs by lazy { getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }
    private var serverUrlState = mutableStateOf("")

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val newUrl = intent?.getStringExtra("url")?.trim().orEmpty()
            if (newUrl.isNotBlank()) {
                val cleanUrl = newUrl.removeSuffix("/")
                prefs.edit().putString(KEY_SERVER_URL, cleanUrl).apply()
                serverUrlState.value = cleanUrl
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val saved = prefs.getString(KEY_SERVER_URL, "") ?: ""
        serverUrlState.value = if (saved.isNotBlank()) saved else DEFAULT_URL

        val filter = IntentFilter("ee.oma.tiwearos.SET_URL")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(receiver, filter)
        }

        setContent {
            MaterialTheme {
                VoiceAssistantScreen(serverUrl = serverUrlState.value)
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        unregisterReceiver(receiver)
    }
}

@Composable
fun VoiceAssistantScreen(serverUrl: String) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val listState = rememberScalingLazyListState()
    val audioManager = remember { context.getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    val focusRequester = remember { FocusRequester() }

    var state by remember { mutableStateOf(AppState.IDLE) }
    var resultText by remember { mutableStateOf("") }
    var usedSearch by remember { mutableStateOf(false) }
    var isSpeaking by remember { mutableStateOf(false) }
    var rotaryAccumulator by remember { mutableFloatStateOf(0f) }

    var activeAudioRecord by remember { mutableStateOf<AudioRecord?>(null) }
    var audioDataStream by remember { mutableStateOf<ByteArrayOutputStream?>(null) }
    var activeMediaPlayer by remember { mutableStateOf<MediaPlayer?>(null) }

    var ttsEngine by remember { mutableStateOf<TextToSpeech?>(null) }
    var ttsReady by remember { mutableStateOf(false) }

    var hasMicPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        )
    }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasMicPermission = granted
    }

    fun setKeepScreenOn(on: Boolean) {
        val window = (context as? Activity)?.window ?: return
        if (on) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    fun stopSpeaking() {
        ttsEngine?.stop()
        try {
            activeMediaPlayer?.let { mp ->
                if (mp.isPlaying) mp.stop()
                mp.release()
            }
        } catch (_: Exception) {
        }
        activeMediaPlayer = null
        isSpeaking = false
        if (state == AppState.RESULT || state == AppState.IDLE) {
            setKeepScreenOn(false)
        }
    }

    DisposableEffect(Unit) {
        var createdTts: TextToSpeech? = null
        createdTts = TextToSpeech(context) { status ->
            if (status == TextToSpeech.SUCCESS) {
                createdTts?.language = Locale("et", "EE")
                createdTts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        ContextCompat.getMainExecutor(context).execute {
                            isSpeaking = true
                            setKeepScreenOn(true)
                        }
                    }

                    override fun onDone(utteranceId: String?) {
                        ContextCompat.getMainExecutor(context).execute {
                            isSpeaking = false
                            setKeepScreenOn(false)
                        }
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        ContextCompat.getMainExecutor(context).execute {
                            isSpeaking = false
                            setKeepScreenOn(false)
                        }
                    }
                })
                ttsReady = true
            }
        }
        ttsEngine = createdTts

        onDispose {
            createdTts.stop()
            createdTts.shutdown()
            try {
                activeMediaPlayer?.release()
            } catch (_: Exception) {
            }
        }
    }

    fun playTartuNlpSpeech(text: String) {
        scope.launch(Dispatchers.IO) {
            try {
                val client = OkHttpClient.Builder()
                    .connectTimeout(12, TimeUnit.SECONDS)
                    .readTimeout(20, TimeUnit.SECONDS)
                    .build()

                val jsonBody = JSONObject().put("text", text).toString()
                val req = Request.Builder()
                    .url("$serverUrl/speak")
                    .post(jsonBody.toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .build()

                val resp = client.newCall(req).execute()
                if (!resp.isSuccessful) return@launch
                val wavBytes = resp.body?.bytes() ?: return@launch

                val wavFile = File(context.cacheDir, "tts_reply.wav")
                wavFile.writeBytes(wavBytes)

                withContext(Dispatchers.Main) {
                    stopSpeaking()
                    isSpeaking = true
                    setKeepScreenOn(true)
                    val mp = MediaPlayer().apply {
                        setDataSource(wavFile.absolutePath)
                        setOnCompletionListener { player ->
                            isSpeaking = false
                            setKeepScreenOn(false)
                            player.release()
                            if (activeMediaPlayer == player) activeMediaPlayer = null
                        }
                        setOnErrorListener { player, _, _ ->
                            isSpeaking = false
                            setKeepScreenOn(false)
                            player.release()
                            if (activeMediaPlayer == player) activeMediaPlayer = null
                            true
                        }
                        prepare()
                        start()
                    }
                    activeMediaPlayer = mp
                }
            } catch (_: Exception) {
                withContext(Dispatchers.Main) {
                    isSpeaking = false
                    setKeepScreenOn(false)
                }
            }
        }
    }

    fun speakIfEnabled(text: String, mode: String, speed: Float) {
        if (text.isBlank() || mode == "off") {
            setKeepScreenOn(false)
            return
        }
        if (mode == "tartunlp") {
            playTartuNlpSpeech(text)
        } else if (mode == "watch" && ttsReady) {
            ttsEngine?.setSpeechRate(speed.coerceIn(0.5f, 2.0f))
            ttsEngine?.speak(
                text,
                TextToSpeech.QUEUE_FLUSH,
                null,
                "tiwearos_${System.currentTimeMillis()}"
            )
        } else {
            setKeepScreenOn(false)
        }
    }

    var resetNextTurn by remember { mutableStateOf(true) }

    fun startRecording(resetTopic: Boolean) {
        stopSpeaking()
        if (!hasMicPermission) {
            permLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }

        resetNextTurn = resetTopic

        try {
            val sampleRate = 16000
            val channelConfig = AudioFormat.CHANNEL_IN_MONO
            val audioFormat = AudioFormat.ENCODING_PCM_16BIT
            val bufferSize = AudioRecord.getMinBufferSize(sampleRate, channelConfig, audioFormat).coerceAtLeast(2048)

            val recorder = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sampleRate,
                channelConfig,
                audioFormat,
                bufferSize
            )

            val outputStream = ByteArrayOutputStream()
            activeAudioRecord = recorder
            audioDataStream = outputStream

            recorder.startRecording()
            state = AppState.RECORDING
            setKeepScreenOn(true)

            scope.launch(Dispatchers.IO) {
                val buffer = ByteArray(bufferSize)
                while (state == AppState.RECORDING && recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    val read = recorder.read(buffer, 0, buffer.size)
                    if (read > 0) {
                        outputStream.write(buffer, 0, read)
                    }
                }
            }
        } catch (e: Exception) {
            resultText = "Mikrofoni viga: ${e.localizedMessage}"
            usedSearch = false
            state = AppState.RESULT
            setKeepScreenOn(false)
        }
    }

    fun stopRecordingAndSend() {
        state = AppState.THINKING
        scope.launch(Dispatchers.IO) {
            try {
                activeAudioRecord?.let {
                    if (it.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        it.stop()
                    }
                    it.release()
                }
                activeAudioRecord = null

                val pcmBytes = audioDataStream?.toByteArray() ?: ByteArray(0)
                audioDataStream = null

                if (pcmBytes.isEmpty()) {
                    withContext(Dispatchers.Main) {
                        resultText = "Heli ei salvestunud."
                        usedSearch = false
                        state = AppState.RESULT
                        setKeepScreenOn(false)
                    }
                    return@launch
                }

                val wavBytes = addWavHeader(pcmBytes, 16000)

                val client = OkHttpClient.Builder()
                    .connectTimeout(15, TimeUnit.SECONDS)
                    .readTimeout(35, TimeUnit.SECONDS)
                    .build()

                val body = MultipartBody.Builder()
                    .setType(MultipartBody.FORM)
                    .addFormDataPart("audio", "audio.wav", wavBytes.toRequestBody("audio/wav".toMediaType()))
                    .addFormDataPart("reset", if (resetNextTurn) "true" else "false")
                    .build()

                val request = Request.Builder()
                    .url("$serverUrl/ask")
                    .post(body)
                    .build()

                val resp = client.newCall(request).execute()
                val responseBody = resp.body?.string().orEmpty()

                withContext(Dispatchers.Main) {
                    if (resp.isSuccessful) {
                        val json = JSONObject(responseBody)
                        val reply = json.optString("reply", "Vastus puudub.")
                        val ttsMode = json.optString("tts_mode", "watch")
                        val ttsSpeed = json.optDouble("tts_speed", 1.0).toFloat()
                        val searchFlag = json.optBoolean("used_search", false)

                        resultText = reply
                        usedSearch = searchFlag
                        state = AppState.RESULT
                        speakIfEnabled(reply, ttsMode, ttsSpeed)
                    } else {
                        resultText = "Serveri viga (${resp.code}):\n${responseBody.take(120)}"
                        usedSearch = false
                        state = AppState.RESULT
                        setKeepScreenOn(false)
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    resultText = "Ühenduse viga:\n${e.localizedMessage ?: "timeout"}"
                    usedSearch = false
                    state = AppState.RESULT
                    setKeepScreenOn(false)
                }
            }
        }
    }

    LaunchedEffect(state, resultText) {
        if (state == AppState.RESULT) {
            listState.scrollToItem(0)
        }
        try {
            focusRequester.requestFocus()
        } catch (_: Exception) {
        }
    }

    Scaffold(
        timeText = { TimeText() },
        positionIndicator = {
            if (state == AppState.RESULT) {
                PositionIndicator(scalingLazyListState = listState)
            }
        }
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .focusRequester(focusRequester)
                .focusable()
                .onRotaryScrollEvent { event ->
                    if (isSpeaking) {
                        rotaryAccumulator += event.verticalScrollPixels
                        if (abs(rotaryAccumulator) > 30f) {
                            val stream = AudioManager.STREAM_MUSIC
                            // Päripäeva keeramine (pixels > 0) teeb valjemaks!
                            val direction = if (rotaryAccumulator > 0) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
                            audioManager.adjustStreamVolume(stream, direction, AudioManager.FLAG_SHOW_UI)
                            rotaryAccumulator = 0f
                        }
                        true
                    } else {
                        false
                    }
                }
        ) {
            if (!hasMicPermission) {
                Box(
                    modifier = Modifier.fillMaxSize().padding(16.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Chip(
                        onClick = { permLauncher.launch(Manifest.permission.RECORD_AUDIO) },
                        label = { Text("Luba mikrofon") },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            } else if (state != AppState.RESULT) {
                Box(
                    modifier = Modifier.fillMaxSize().padding(12.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        when (state) {
                            AppState.IDLE -> {
                                Button(
                                    onClick = { startRecording(resetTopic = true) },
                                    modifier = Modifier.size(76.dp),
                                    colors = ButtonDefaults.primaryButtonColors(backgroundColor = Color(0xFF1565C0))
                                ) {
                                    Text("Räägi", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                                }
                                Spacer(modifier = Modifier.height(6.dp))
                                Text("Puuduta ja räägi", fontSize = 11.sp, color = Color(0xFFAAAAAA))
                            }

                            AppState.RECORDING -> {
                                Button(
                                    onClick = { stopRecordingAndSend() },
                                    modifier = Modifier.size(76.dp),
                                    colors = ButtonDefaults.primaryButtonColors(backgroundColor = Color(0xFFD32F2F))
                                ) {
                                    Text("Lõpeta", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                                }
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = if (resetNextTurn) "Kuulan (uus teema)..." else "Kuulan (jätkan teemat)...",
                                    fontSize = 11.sp,
                                    color = Color(0xFFFF8A80),
                                    textAlign = TextAlign.Center
                                )
                            }

                            AppState.THINKING -> {
                                CircularProgressIndicator(modifier = Modifier.size(48.dp))
                                Spacer(modifier = Modifier.height(10.dp))
                                Text("Gemini mõtleb...", fontSize = 12.sp, color = Color(0xFF81C784))
                            }

                            else -> {}
                        }
                    }
                }
            } else {
                ScalingLazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(top = 28.dp, bottom = 36.dp, start = 10.dp, end = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (isSpeaking) {
                        item {
                            CompactChip(
                                onClick = { stopSpeaking() },
                                label = { Text("Vaigista kõne", fontSize = 11.sp) },
                                colors = ChipDefaults.primaryChipColors(backgroundColor = Color(0xFFE65100)),
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }

                    if (usedSearch) {
                        item {
                            Text(
                                text = "Veebiotsing",
                                fontSize = 10.sp,
                                color = Color(0xFF64B5F6),
                                modifier = Modifier.padding(horizontal = 6.dp)
                            )
                        }
                    }

                    item {
                        Card(
                            onClick = { stopSpeaking() },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = resultText,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                color = Color.White
                            )
                        }
                    }

                    item {
                        Chip(
                            onClick = { startRecording(resetTopic = false) },
                            label = { Text("Jätka teemat") },
                            colors = ChipDefaults.primaryChipColors(backgroundColor = Color(0xFF1565C0)),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    item {
                        Chip(
                            onClick = { startRecording(resetTopic = true) },
                            label = { Text("Uus teema") },
                            colors = ChipDefaults.secondaryChipColors(),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    item {
                        CompactChip(
                            onClick = {
                                val sendIntent = Intent().apply {
                                    action = Intent.ACTION_SEND
                                    putExtra(Intent.EXTRA_TEXT, resultText)
                                    type = "text/plain"
                                }
                                val shareIntent = Intent.createChooser(sendIntent, "Jaga vastust")
                                try {
                                    context.startActivity(shareIntent)
                                } catch (_: Exception) {
                                }
                            },
                            label = { Text("Jaga...", fontSize = 11.sp) },
                            colors = ChipDefaults.secondaryChipColors(),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }
        }
    }
}

fun addWavHeader(pcmData: ByteArray, sampleRate: Int = 16000): ByteArray {
    val totalDataLen = pcmData.size + 36
    val byteRate = sampleRate * 2 * 1
    val header = ByteArray(44)
    val bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
    bb.put("RIFF".toByteArray())
    bb.putInt(totalDataLen)
    bb.put("WAVE".toByteArray())
    bb.put("fmt ".toByteArray())
    bb.putInt(16)
    bb.putShort(1.toShort())
    bb.putShort(1.toShort())
    bb.putInt(sampleRate)
    bb.putInt(byteRate)
    bb.putShort(2.toShort())
    bb.putShort(16.toShort())
    bb.put("data".toByteArray())
    bb.putInt(pcmData.size)
    return header + pcmData
}

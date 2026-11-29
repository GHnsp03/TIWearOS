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
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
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
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit

private const val PREFS_NAME = "tiwearos_prefs"
private const val KEY_SERVER_URL = "server_url"
private const val DEFAULT_URL = "https://bills-diary-hearing-blogging.trycloudflare.com"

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

    var state by remember { mutableStateOf(AppState.IDLE) }
    var resultText by remember { mutableStateOf("") }
    var activeAudioRecord by remember { mutableStateOf<AudioRecord?>(null) }
    var audioDataStream by remember { mutableStateOf<ByteArrayOutputStream?>(null) }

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

    fun startRecording() {
        if (!hasMicPermission) {
            permLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }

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
                        state = AppState.RESULT
                        setKeepScreenOn(false)
                    }
                    return@launch
                }

                val wavBytes = addWavHeader(pcmBytes, 16000)

                val client = OkHttpClient.Builder()
                    .connectTimeout(12, TimeUnit.SECONDS)
                    .readTimeout(25, TimeUnit.SECONDS)
                    .build()

                val body = MultipartBody.Builder()
                    .setType(MultipartBody.FORM)
                    .addFormDataPart("audio", "audio.wav", wavBytes.toRequestBody("audio/wav".toMediaType()))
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
                        resultText = json.optString("reply", "Vastus puudub.")
                    } else {
                        resultText = "Serveri viga (${resp.code}):\n${responseBody.take(120)}"
                    }
                    state = AppState.RESULT
                    setKeepScreenOn(false)
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    resultText = "Ühenduse viga:\n${e.localizedMessage ?: "timeout"}"
                    state = AppState.RESULT
                    setKeepScreenOn(false)
                }
            }
        }
    }

    Scaffold(
        timeText = { TimeText() },
        positionIndicator = { PositionIndicator(scalingLazyListState = listState) }
    ) {
        ScalingLazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = 28.dp, bottom = 28.dp, start = 12.dp, end = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            if (!hasMicPermission) {
                item {
                    Chip(
                        onClick = { permLauncher.launch(Manifest.permission.RECORD_AUDIO) },
                        label = { Text("Luba mikrofon") },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            } else {
                when (state) {
                    AppState.IDLE -> {
                        item {
                            Button(
                                onClick = { startRecording() },
                                modifier = Modifier.size(76.dp),
                                colors = ButtonDefaults.primaryButtonColors(backgroundColor = Color(0xFF1976D2))
                            ) {
                                Text("Räägi", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                            }
                        }
                        item {
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = "Puuduta ja räägi",
                                fontSize = 11.sp,
                                color = Color(0xFFAAAAAA)
                            )
                        }
                    }

                    AppState.RECORDING -> {
                        item {
                            Button(
                                onClick = { stopRecordingAndSend() },
                                modifier = Modifier.size(76.dp),
                                colors = ButtonDefaults.primaryButtonColors(backgroundColor = Color(0xFFD32F2F))
                            ) {
                                Text("Lõpeta", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                            }
                        }
                        item {
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = "Kuulan... Puuduta lõpetamiseks",
                                fontSize = 11.sp,
                                color = Color(0xFFFF8A80),
                                textAlign = TextAlign.Center
                            )
                        }
                    }

                    AppState.THINKING -> {
                        item {
                            CircularProgressIndicator(modifier = Modifier.size(48.dp))
                        }
                        item {
                            Spacer(modifier = Modifier.height(10.dp))
                            Text("Gemini mõtleb...", fontSize = 12.sp, color = Color(0xFF81C784))
                        }
                    }

                    AppState.RESULT -> {
                        item {
                            Card(
                                onClick = { state = AppState.IDLE },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(modifier = Modifier.fillMaxWidth()) {
                                    Text(
                                        text = resultText,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = Color.White
                                    )
                                }
                            }
                        }
                        item {
                            Spacer(modifier = Modifier.height(8.dp))
                            CompactChip(
                                onClick = {
                                    state = AppState.IDLE
                                    startRecording()
                                },
                                label = { Text("Uus küsimus") }
                            )
                        }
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

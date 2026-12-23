package com.metrolist.android.car

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.annotation.RequiresApi
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.media.CarAudioRecord
import androidx.car.app.model.Action
import androidx.car.app.model.Header
import androidx.car.app.model.MessageTemplate
import androidx.car.app.model.Template
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.metrolist.android.R
import com.metrolist.shared.settings.Settings
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import timber.log.Timber

private const val MAX_CAR_VOICE_RECORD_MS = 15_000L

// Captures the car microphone through CarAudioRecord and feeds it to SpeechRecognizer so the app's configured
// voice search language applies on Android Auto instead of the host SearchTemplate's system-only locale.
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal class CarVoiceSearchScreen(
    carContext: CarContext,
    private val media: CarMediaConnection,
) : Screen(carContext) {
    private val audioManager = carContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var audioFocusRequest: AudioFocusRequest? = null
    private var carAudioRecord: CarAudioRecord? = null
    private var speechRecognizer: SpeechRecognizer? = null
    private var readFd: ParcelFileDescriptor? = null
    private var writeStream: ParcelFileDescriptor.AutoCloseOutputStream? = null
    private var recordJob: Job? = null
    private var timeoutJob: Job? = null

    private var isListening = false
    private var partialText = ""
    private var errorMessage: String? = null

    init {
        lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) {
                    if (!isListening && errorMessage == null) {
                        startListening()
                    }
                }

                override fun onStop(owner: LifecycleOwner) {
                    stopListening()
                }

                override fun onDestroy(owner: LifecycleOwner) {
                    stopListening()
                }
            },
        )
    }

    private fun configuredLanguageTag(): String? = Settings.shared.voiceSearchLanguageTag?.replace('_', '-')

    private fun startListening() {
        stopListening()

        if (ContextCompat.checkSelfPermission(carContext, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            errorMessage = carContext.getString(R.string.car_voice_search_permission_required)
            invalidate()
            return
        }

        if (!SpeechRecognizer.isRecognitionAvailable(carContext)) {
            errorMessage = carContext.getString(R.string.voice_search_unavailable)
            invalidate()
            return
        }

        try {
            val focusRequest =
                AudioFocusRequest
                    .Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                    .setAudioAttributes(
                        AudioAttributes
                            .Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build(),
                    ).build()
            audioManager.requestAudioFocus(focusRequest)
            audioFocusRequest = focusRequest

            val pipe = ParcelFileDescriptor.createPipe()
            val pipeRead = pipe[0]
            val pipeWrite = pipe[1]
            readFd = pipeRead
            val outputStream = ParcelFileDescriptor.AutoCloseOutputStream(pipeWrite)
            writeStream = outputStream

            val record = CarAudioRecord.create(carContext)
            carAudioRecord = record
            record.startRecording()

            recordJob =
                lifecycleScope.launch(Dispatchers.IO) {
                    val buffer = ByteArray(CarAudioRecord.AUDIO_CONTENT_BUFFER_SIZE)
                    try {
                        while (isActive) {
                            val bytesRead = record.read(buffer, 0, buffer.size)
                            if (bytesRead < 0) break
                            if (bytesRead > 0) {
                                outputStream.write(buffer, 0, bytesRead)
                            }
                        }
                    } catch (_: IOException) {
                        // Pipe closed when recognition ends.
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        Timber.w(error, "Car audio recording failed")
                    } finally {
                        runCatching { outputStream.close() }
                    }
                }

            val language = configuredLanguageTag()
            val intent =
                Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, carContext.packageName)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipeRead)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, CarAudioRecord.AUDIO_CONTENT_SAMPLING_RATE)
                    if (language != null) {
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE, language)
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, language)
                    }
                }

            val recognizer =
                SpeechRecognizer.createSpeechRecognizer(carContext).apply {
                    setRecognitionListener(
                        object : RecognitionListener {
                            override fun onReadyForSpeech(params: Bundle?) = Unit

                            override fun onBeginningOfSpeech() = Unit

                            override fun onRmsChanged(rmsdB: Float) = Unit

                            override fun onBufferReceived(buffer: ByteArray?) = Unit

                            override fun onEndOfSpeech() {
                                stopRecordingOnly()
                            }

                            override fun onError(error: Int) {
                                Timber.w("Car voice search error: %d", error)
                                stopListening()
                                errorMessage =
                                    carContext.getString(
                                        when (error) {
                                            SpeechRecognizer.ERROR_NO_MATCH,
                                            SpeechRecognizer.ERROR_SPEECH_TIMEOUT,
                                            -> R.string.car_voice_search_no_match

                                            else -> R.string.voice_search_unavailable
                                        },
                                    )
                                invalidate()
                            }

                            override fun onResults(results: Bundle?) {
                                val spoken =
                                    results
                                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                                        ?.firstOrNull { it.isNotBlank() }
                                        ?.trim()
                                stopListening()
                                if (!spoken.isNullOrEmpty()) {
                                    screenManager.pop()
                                    screenManager.pushWithinLimit(CarSearchScreen(carContext, media, initialQuery = spoken))
                                } else {
                                    errorMessage = carContext.getString(R.string.car_voice_search_no_match)
                                    invalidate()
                                }
                            }

                            override fun onPartialResults(partialResults: Bundle?) {
                                val partial =
                                    partialResults
                                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                                        ?.firstOrNull { it.isNotBlank() }
                                        ?.trim()
                                if (!partial.isNullOrEmpty() && partial != partialText) {
                                    partialText = partial
                                    invalidate()
                                }
                            }

                            override fun onEvent(
                                eventType: Int,
                                params: Bundle?,
                            ) = Unit
                        },
                    )
                }
            speechRecognizer = recognizer

            isListening = true
            partialText = ""
            errorMessage = null
            recognizer.startListening(intent)
            timeoutJob =
                lifecycleScope.launch {
                    delay(MAX_CAR_VOICE_RECORD_MS)
                    stopRecordingOnly()
                }
            invalidate()
        } catch (error: CancellationException) {
            stopListening()
            throw error
        } catch (error: Exception) {
            Timber.w(error, "Could not start car voice search")
            stopListening()
            errorMessage = carContext.getString(R.string.voice_search_unavailable)
            invalidate()
        }
    }

    private fun stopRecordingOnly() {
        timeoutJob?.cancel()
        timeoutJob = null
        recordJob?.cancel()
        recordJob = null
        runCatching { carAudioRecord?.stopRecording() }
        carAudioRecord = null
        runCatching { writeStream?.close() }
        writeStream = null
    }

    private fun stopListening() {
        stopRecordingOnly()
        runCatching {
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
        }
        speechRecognizer = null
        runCatching { readFd?.close() }
        readFd = null
        audioFocusRequest?.let { request ->
            runCatching { audioManager.abandonAudioFocusRequest(request) }
        }
        audioFocusRequest = null
        isListening = false
    }

    override fun onGetTemplate(): Template {
        val header =
            Header
                .Builder()
                .setStartHeaderAction(Action.BACK)
                .setTitle(carContext.getString(R.string.voice_search))
                .build()
        val language = configuredLanguageTag()
        val message =
            when {
                errorMessage != null -> errorMessage!!
                partialText.isNotBlank() -> partialText
                language != null -> "${carContext.getString(R.string.listening)} ($language)"
                else -> carContext.getString(R.string.listening)
            }
        val builder = MessageTemplate.Builder(message).setHeader(header)
        if (isListening) {
            builder
                .setLoading(true)
                .addAction(
                    Action
                        .Builder()
                        .setTitle(carContext.getString(R.string.cancel))
                        .setOnClickListener {
                            stopListening()
                            screenManager.pop()
                        }.build(),
                )
        } else {
            builder
                .addAction(
                    Action
                        .Builder()
                        .setTitle(carContext.getString(R.string.retry))
                        .setOnClickListener { startListening() }
                        .build(),
                ).addAction(
                    Action
                        .Builder()
                        .setTitle(carContext.getString(R.string.cancel))
                        .setOnClickListener { screenManager.pop() }
                        .build(),
                )
        }
        return builder.build()
    }
}

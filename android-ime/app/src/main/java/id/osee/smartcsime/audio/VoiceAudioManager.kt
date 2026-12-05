package id.osee.smartcsime.audio

import android.content.Context
import android.content.Intent
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.Build
import androidx.core.content.FileProvider
import java.io.File

/**
 * Handles CS microphone recording (16kHz mono M4A/AAC for tiny ~18KB upload),
 * in-keyboard preview playback, and FileProvider universal sharing (Mode B fallback).
 */
class VoiceAudioManager(private val context: Context) {
    private var recorder: MediaRecorder? = null
    private var currentRecordFile: File? = null
    private var player: MediaPlayer? = null

    fun voiceCacheDir(): File = File(context.cacheDir, "voice_notes").apply { mkdirs() }

    fun startRecording(): File {
        stopRecording()
        val outFile = File(voiceCacheDir(), "rec_${System.currentTimeMillis()}.m4a")
        val mr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(context)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }
        mr.apply {
            setAudioSource(MediaRecorder.AudioSource.MIC)
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            setAudioSamplingRate(16000)
            setAudioEncodingBitRate(24000)
            setAudioChannels(1)
            setOutputFile(outFile.absolutePath)
            prepare()
            start()
        }
        recorder = mr
        currentRecordFile = outFile
        return outFile
    }

    fun stopRecording(): File? {
        val file = currentRecordFile
        runCatching {
            recorder?.stop()
        }
        runCatching {
            recorder?.release()
        }
        recorder = null
        currentRecordFile = null
        return if (file != null && file.exists() && file.length() > 512) file else null
    }

    fun togglePreview(audioFile: File, onStateChanged: (playing: Boolean) -> Unit) {
        val existing = player
        if (existing != null && existing.isPlaying) {
            stopPreview()
            onStateChanged(false)
            return
        }
        stopPreview()
        val mp = MediaPlayer().apply {
            setDataSource(audioFile.absolutePath)
            setOnCompletionListener {
                stopPreview()
                onStateChanged(false)
            }
            prepare()
            start()
        }
        player = mp
        onStateChanged(true)
    }

    fun stopPreview() {
        runCatching { player?.stop() }
        runCatching { player?.release() }
        player = null
    }

    fun shareAudioUniversal(audioFile: File, targetPackage: String? = null) {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            audioFile,
        )
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "audio/ogg"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (!targetPackage.isNullOrBlank()) {
                setPackage(targetPackage)
            }
        }
        val chooser = Intent.createChooser(shareIntent, "Kirim Voice Note OSEE").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching {
            if (!targetPackage.isNullOrBlank()) {
                context.startActivity(shareIntent)
            } else {
                context.startActivity(chooser)
            }
        }.onFailure {
            context.startActivity(chooser)
        }
    }

    fun release() {
        stopRecording()
        stopPreview()
    }
}

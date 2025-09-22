package at.wollersberger.audiostreamer

import android.Manifest
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager.ADJUST_LOWER
import android.media.AudioManager.ADJUST_RAISE
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.IBinder
import android.os.Process
import android.support.v4.media.session.MediaSessionCompat
import android.util.Log
import androidx.annotation.RequiresPermission
import androidx.core.app.NotificationCompat
import androidx.media.VolumeProviderCompat
import java.io.File
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.experimental.and

class AudioCaptureService : Service() {
    private lateinit var mediaProjectionManager: MediaProjectionManager
    private var mediaProjection: MediaProjection? = null

    private lateinit var audioCaptureThread: Thread
    private var audioRecord: AudioRecord? = null

    private var currentVolume: Float = 1.0f // Default: 100% volume
    private lateinit var mediaSession: MediaSessionCompat
    private lateinit var volumeProvider: VolumeProviderCompat

    override fun onCreate() {
        super.onCreate()
        mediaProjectionManager = getSystemService(MediaProjectionManager::class.java)

        createNotificationChannel()

        val notification = NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setContentTitle("Capturing system audio")
            .setContentText("Audio capture in progress")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now) // required
            .setOngoing(true) // makes it persistent
            .build()

        startForeground(SERVICE_ID, notification)

        mediaSession = MediaSessionCompat(this, "AudioStreamer")
        mediaSession.setFlags(MediaSessionCompat.FLAG_HANDLES_TRANSPORT_CONTROLS or MediaSessionCompat.FLAG_HANDLES_MEDIA_BUTTONS)

        volumeProvider = object : VolumeProviderCompat(VOLUME_CONTROL_ABSOLUTE, 100,
            (currentVolume*100).toInt()
        ) {
            override fun onAdjustVolume(direction: Int) {
                val newVolume = when (direction) {
                    ADJUST_RAISE -> (currentVolume * 100 + 5).coerceAtMost(100)
                    ADJUST_LOWER -> (currentVolume * 100 - 5).coerceAtLeast(0)
                    else -> currentVolume * 100
                }
                setVolume(newVolume / 100f)
            }

            override fun onSetVolumeTo(volume: Int) {
                setVolume(volume / 100f)
            }
        }
        mediaSession.setPlaybackToRemote(volumeProvider)
        mediaSession.isActive = true


    }

    private fun createNotificationChannel() {
        val serviceChannel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            "Audio Capture Service Channel",
            NotificationManager.IMPORTANCE_LOW
        )
        val manager = getSystemService(NotificationManager::class.java)
        manager?.createNotificationChannel(serviceChannel)
    }


    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return if (intent != null) {
            when (intent.action) {
                ACTION_START -> {
                    @Suppress("DEPRECATION")
                    mediaProjection =
                        mediaProjectionManager.getMediaProjection(
                            Activity.RESULT_OK,
                            intent.getParcelableExtra(EXTRA_RESULT_DATA)!!
                        ) as MediaProjection
                    startAudioCapture()
                    START_STICKY
                }
                ACTION_STOP -> {
                    stopAudioCapture()
                    START_NOT_STICKY
                }
                else -> throw IllegalArgumentException("Unexpected action received: ${intent.action}")
            }
        } else {
            START_NOT_STICKY
        }
    }

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    private fun startAudioCapture() {
        val config = AudioPlaybackCaptureConfiguration.Builder(mediaProjection!!)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA) // TODO provide UI options for inclusion/exclusion
            .build()

        /**
         * Using hardcoded values for the audio format, Mono PCM samples with a sample rate of 8000Hz
         * These can be changed according to your application's needs
         */
        val audioFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(48000)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()

        audioRecord = AudioRecord.Builder()
            .setAudioFormat(audioFormat)
            // For optimal performance, the buffer size
            // can be optionally specified to store audio samples.
            // If the value is not specified,
            // uses a single frame and lets the
            // native code figure out the minimum buffer size.
            .setBufferSizeInBytes(BUFFER_SIZE_IN_BYTES)
            .setAudioPlaybackCaptureConfig(config)
            .build()

        audioRecord!!.startRecording()
        audioCaptureThread = thread(start = true, isDaemon = true) {
            val outputFile = createAudioFile()
            Log.d(LOG_TAG, "Created file for capture target: ${outputFile.absolutePath}")
            //writeAudioToFile(outputFile)
            streamAudioOverUDP()
        }
    }

    fun setVolume(volume: Float) {
        currentVolume = volume.coerceIn(0f, 1f) // Clamp between 0 and 1

        if (::volumeProvider.isInitialized) { // Check if volumeProvider has been initialized
            volumeProvider.currentVolume = (currentVolume * 100).toInt()
        }
    }

    private fun streamAudioOverUDP() {
        val socket = DatagramSocket() // Auto-binds to a free port
        val targetAddress = InetAddress.getByName("192.168.178.119") // Replace with receiver IP
        val targetPort = 5004 // Replace with receiver port
        val capturedAudioSamples = ShortArray(NUM_SAMPLES_PER_READ)
        val packetBuffer = ByteArray(BUFFER_SIZE_IN_BYTES + 12) // Extra 12 bytes for RTP header (optional)

        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)

        socket.trafficClass = 0x18 // IP_TOS for low latency (DSCP CS4/AF41)

        while (!audioCaptureThread.isInterrupted) {
            audioRecord?.read(capturedAudioSamples, 0, NUM_SAMPLES_PER_READ)

            for (i in 0 until NUM_SAMPLES_PER_READ) {
                capturedAudioSamples[i] = (capturedAudioSamples[i] * currentVolume).toInt().toShort()
            }

            // Convert to byte array (little-endian PCM)
            val pcmBytes = capturedAudioSamples.toByteArray()

            // Option 1: Raw UDP (simplest, lowest latency)
            val udpPacket = DatagramPacket(pcmBytes, pcmBytes.size, targetAddress, targetPort)
            socket.send(udpPacket)

            // Option 2: RTP-wrapped (compatible with FFmpeg/GStreamer)
            //addRtpHeader(packetBuffer, pcmBytes) // See helper function below
            //val rtpPacket = DatagramPacket(packetBuffer, packetBuffer.size, targetAddress, targetPort)
            //socket.send(rtpPacket)
        }
        socket.close()
    }

    private var sequenceNumber = 0;
    private var timestamp = 0

    private fun addRtpHeader(destination: ByteArray, pcmData: ByteArray) {
        // RTP header (12 bytes): Version(2), Padding(1), Extension(1), CSRC Count(4),
        // Marker(1), Payload Type(7), Sequence Number(16), Timestamp(32), SSRC(32)
        destination[0] = 0x80.toByte() // Version 2, no padding/extensions/CSRC
        destination[1] = 96.toByte()   // Payload type 96 (dynamic for PCM)
        // Sequence number (big-endian, increment per packet)
        destination[2] = (sequenceNumber shr 8).toByte()
        destination[3] = sequenceNumber.and(0xFF).toByte()
        sequenceNumber++
        // Timestamp (increment by NUM_SAMPLES_PER_READ per packet)
        timestamp += NUM_SAMPLES_PER_READ
        destination[4] = (timestamp shr 24).toByte()
        destination[5] = (timestamp shr 16).toByte()
        destination[6] = (timestamp shr 8).toByte()
        destination[7] = timestamp.and(0xFF).toByte()
        // SSRC (randomly generated, e.g., hash of IP/port)
        destination[8] = 0x12.toByte()
        destination[9] = 0x34.toByte()
        destination[10] = 0x56.toByte()
        destination[11] = 0x78.toByte()
        // Copy PCM data after header
        System.arraycopy(pcmData, 0, destination, 12, pcmData.size)
    }

    private fun createAudioFile(): File {
        val audioCapturesDirectory = File(getExternalFilesDir(null), "/AudioCaptures")
        if (!audioCapturesDirectory.exists()) {
            audioCapturesDirectory.mkdirs()
        }
        val timestamp = SimpleDateFormat("dd-MM-yyyy-hh-mm-ss", Locale.GERMAN).format(Date())
        val fileName = "Capture-$timestamp.pcm"
        return File(audioCapturesDirectory.absolutePath + "/" + fileName)
    }

    private fun writeAudioToFile(outputFile: File) {
        val fileOutputStream = FileOutputStream(outputFile)
        val capturedAudioSamples = ShortArray(NUM_SAMPLES_PER_READ)

        while (!audioCaptureThread.isInterrupted) {
            audioRecord?.read(capturedAudioSamples, 0, NUM_SAMPLES_PER_READ)

            // This loop should be as fast as possible to avoid artifacts in the captured audio
            // You can uncomment the following line to see the capture samples but
            // that will incur a performance hit due to logging I/O.
            // Log.v(LOG_TAG, "Audio samples captured: ${capturedAudioSamples.toList()}")

            fileOutputStream.write(
                capturedAudioSamples.toByteArray(),
                0,
                BUFFER_SIZE_IN_BYTES
            )
        }

        fileOutputStream.close()
        Log.d(LOG_TAG, "Audio capture finished for ${outputFile.absolutePath}. File size is ${outputFile.length()} bytes.")
    }

    private fun stopAudioCapture() {
        requireNotNull(mediaProjection) { "Tried to stop audio capture, but there was no ongoing capture in place!" }

        val socket = DatagramSocket() // Auto-binds to a free port
        val targetAddress = InetAddress.getByName("192.168.178.119") // Replace with receiver IP
        val targetPort = 5004 // Replace with receiver port
        try {
            // Send an empty RTP packet with Marker bit (bit 0 of byte 1)
            val endPacket = ByteArray(12) // RTP header only
            endPacket[0] = 0x80.toByte() // Version 2
            endPacket[1] = (96 or 0x80).toByte() // Payload type 96 + Marker bit
            // Sequence number/timestamp/SSRC can be arbitrary
            val udpPacket = DatagramPacket(endPacket, endPacket.size, targetAddress, targetPort)
            socket.send(udpPacket)
        } catch (e: Exception) {
            Log.e(LOG_TAG, "Failed to send end-of-stream packet", e)
        } finally {
            socket.close()
        }

        mediaSession.release()

        audioCaptureThread.interrupt()
        audioCaptureThread.join()

        audioRecord!!.stop()
        audioRecord!!.release()
        audioRecord = null

        mediaProjection!!.stop()
        stopSelf()
    }

    override fun onBind(p0: Intent?): IBinder? = null

    private fun ShortArray.toByteArray(): ByteArray {
        // Samples get translated into bytes following little-endianness:
        // least significant byte first and the most significant byte last
        val bytes = ByteArray(size * 2)
        for (i in 0 until size) {
            bytes[i * 2] = (this[i] and 0x00FF).toByte()
            bytes[i * 2 + 1] = (this[i].toInt() shr 8).toByte()
            this[i] = 0
        }
        return bytes
    }

    companion object {
        private const val LOG_TAG = "AudioCaptureService"
        private const val SERVICE_ID = 123
        private const val NOTIFICATION_CHANNEL_ID = "AudioCapture channel"

        private const val NUM_SAMPLES_PER_READ = 256
        private const val BYTES_PER_SAMPLE = 4 // 2 bytes since we hardcoded the PCM 16-bit format
        private const val BUFFER_SIZE_IN_BYTES = NUM_SAMPLES_PER_READ * BYTES_PER_SAMPLE

        const val ACTION_START = "AudioCaptureService:Start"
        const val ACTION_STOP = "AudioCaptureService:Stop"
        const val EXTRA_RESULT_DATA = "AudioCaptureService:Extra:ResultData"
    }

}

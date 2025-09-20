package at.wollersberger.audiostreamer

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import at.wollersberger.audiostreamer.ui.theme.AudioStreamerTheme

class MainActivity : ComponentActivity() {

    private lateinit var projectionManager: MediaProjectionManager

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager

        setContent {
            AudioStreamerTheme {
                var isCapturing by remember { mutableStateOf(false) }

                val captureLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.StartActivityForResult()
                ) { result ->
                    if (result.resultCode == RESULT_OK && result.data != null) {
                        val serviceIntent = Intent(this, AudioCaptureService::class.java).apply {
                            action = AudioCaptureService.ACTION_START
                            putExtra(EXTRA_RESULT_CODE, result.resultCode)
                            putExtra(AudioCaptureService.EXTRA_RESULT_DATA, result.data)
                        }
                        ContextCompat.startForegroundService(this, serviceIntent)
                        isCapturing = true
                        Toast.makeText(
                            this,
                            "MediaProjection permission granted. Capture started.",
                            Toast.LENGTH_SHORT
                        ).show()
                    } else {
                        Toast.makeText(
                            this,
                            "MediaProjection permission denied.",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }

                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Button(
                        onClick = {
                            if (hasRecordAudioPermission()) {
                                val intent = projectionManager.createScreenCaptureIntent()
                                captureLauncher.launch(intent)
                            } else {
                                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), RECORD_AUDIO_REQUEST_CODE)
                            }
                        },
                        enabled = !isCapturing
                    ) {
                        Text("Start Capture")
                    }

                    Spacer(modifier = Modifier.height(16.dp))

                    Button(
                        onClick = {
                            val stopIntent = Intent(this@MainActivity, AudioCaptureService::class.java).apply {
                                action = AudioCaptureService.ACTION_STOP
                            }
                            ContextCompat.startForegroundService(this@MainActivity, stopIntent)
                            isCapturing = false
                        },
                        enabled = isCapturing
                    ) {
                        Text("Stop Capture")
                    }
                }
            }
        }
    }

    private fun hasRecordAudioPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        if (requestCode == RECORD_AUDIO_REQUEST_CODE) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                Toast.makeText(
                    this,
                    "Permissions granted. Press start again.",
                    Toast.LENGTH_SHORT
                ).show()
            } else {
                Toast.makeText(
                    this,
                    "Permissions denied.",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
    }

    companion object {
        const val EXTRA_RESULT_CODE = "extra_result_code"
        private const val RECORD_AUDIO_REQUEST_CODE = 42
    }
}

@Preview(showBackground = true)
@Composable
fun MainActivityPreview() {
    AudioStreamerTheme {
        Text("Hello Android")
    }
}

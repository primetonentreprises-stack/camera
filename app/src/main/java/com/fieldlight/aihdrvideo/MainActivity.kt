package com.fieldlight.aihdrvideo

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.hardware.camera2.CaptureRequest
import android.util.Size
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraSelector
import androidx.camera.core.DynamicRange
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.camera.core.Camera
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

@OptIn(ExperimentalCamera2Interop::class)
class MainActivity : ComponentActivity() {
    private var videoCapture: VideoCapture<Recorder>? = null
    private var activeRecording: Recording? = null
    private var camera: Camera? = null
    private lateinit var cameraExecutor: ExecutorService
    private var previewView: PreviewView? = null
    private var previewUseCase: Preview? = null
    private var exposureAnalysis: ImageAnalysis? = null
    private val exposureControllerRef = AtomicReference<ExposureStabilityController?>(null)

    private var recordingState by mutableStateOf(false)
    private var statusText by mutableStateOf("Starting camera…")
    private var lastSavedText by mutableStateOf("Videos save to Movies / AIHDRVideo")
    private var permissionText by mutableStateOf<String?>(null)
    private var cameraReady by mutableStateOf(false)
    private var finishing by mutableStateOf(false)
    private var showStatus by mutableStateOf(true)
    private var qualityLabel by mutableStateOf<String?>(null)

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants[Manifest.permission.CAMERA] == true ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        ) {
            permissionText = null
            when {
                !cameraReady -> startCamera()
                canSaveVideos() -> showReady()
                else -> showProblem("Storage permission is needed to save videos. Allow it in Settings.")
            }
        } else {
            permissionText = "Camera permission is required to use the video camera."
            showProblem("Camera permission needed")
        }
    }

    private fun showReady() {
        statusText = "Ready"
        showStatus = false
    }

    private fun showProblem(message: String) {
        statusText = message
        showStatus = true
    }

    /** Android 9 and older need a runtime permission to write to shared storage. */
    private fun canSaveVideos(): Boolean =
        Build.VERSION.SDK_INT > Build.VERSION_CODES.P ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED

    private fun keepScreenOn(on: Boolean) {
        if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        cameraExecutor = Executors.newSingleThreadExecutor()
        setContent {
            MaterialTheme {
                VideoCameraScreen(
                    isRecording = recordingState,
                    status = statusText,
                    savedInfo = lastSavedText,
                    permissionMessage = permissionText,
                    showStatus = showStatus,
                    canRecord = cameraReady && !finishing,
                    qualityLabel = qualityLabel,
                    onRecordClick = { toggleRecording() },
                    onPermissionClick = { requestPermissionsIfNeeded() }
                )
            }
        }
        requestPermissionsIfNeeded()
    }

    private fun requestPermissionsIfNeeded() {
        val missing = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            missing += Manifest.permission.CAMERA
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            missing += Manifest.permission.RECORD_AUDIO
        }
        if (!canSaveVideos()) missing += Manifest.permission.WRITE_EXTERNAL_STORAGE
        if (missing.isEmpty()) startCamera() else permissionLauncher.launch(missing.toTypedArray())
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                // Kenya uses 50 Hz mains lighting. Request 50 Hz AE anti-banding
                // on both preview and encoded video use cases to reduce light flicker.
                val previewBuilder = Preview.Builder()
                val previewExtender = Camera2Interop.Extender(previewBuilder)
                previewExtender.setCaptureRequestOption(
                    CaptureRequest.CONTROL_AE_ANTIBANDING_MODE,
                    CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_50HZ
                )
                // Avoid aggressive ISP edge enhancement that can create coloured
                // halos along rooflines, tree branches and other high-contrast edges.
                previewExtender.setCaptureRequestOption(
                    CaptureRequest.EDGE_MODE,
                    CaptureRequest.EDGE_MODE_FAST
                )
                // Ask the device ISP for its higher-quality per-frame processing.
                // Unsupported modes are ignored by camera implementations.
                previewExtender.setCaptureRequestOption(
                    CaptureRequest.NOISE_REDUCTION_MODE,
                    CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY
                )
                previewExtender.setCaptureRequestOption(
                    CaptureRequest.HOT_PIXEL_MODE,
                    CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY
                )
                previewExtender.setCaptureRequestOption(
                    CaptureRequest.SHADING_MODE,
                    CaptureRequest.SHADING_MODE_HIGH_QUALITY
                )
                previewExtender.setCaptureRequestOption(
                    CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE,
                    CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY
                )
                previewExtender.setCaptureRequestOption(
                    CaptureRequest.TONEMAP_MODE,
                    CaptureRequest.TONEMAP_MODE_HIGH_QUALITY
                )
                val preview = previewBuilder.build()
                previewUseCase = preview
                val view = previewView
                if (view != null) preview.setSurfaceProvider(view.surfaceProvider)

                val recorder = Recorder.Builder()
                    .setQualitySelector(
                        QualitySelector.fromOrderedList(
                            listOf(Quality.FHD, Quality.HD, Quality.SD),
                            FallbackStrategy.lowerQualityOrHigherThan(Quality.SD)
                        )
                    )
                    .build()
                val videoBuilder = VideoCapture.Builder(recorder)
                Camera2Interop.Extender(videoBuilder).setCaptureRequestOption(
                    CaptureRequest.CONTROL_AE_ANTIBANDING_MODE,
                    CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_50HZ
                )
                Camera2Interop.Extender(videoBuilder).setCaptureRequestOption(
                    CaptureRequest.EDGE_MODE,
                    CaptureRequest.EDGE_MODE_FAST
                )
                Camera2Interop.Extender(videoBuilder).setCaptureRequestOption(
                    CaptureRequest.NOISE_REDUCTION_MODE,
                    CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY
                )
                Camera2Interop.Extender(videoBuilder).setCaptureRequestOption(
                    CaptureRequest.HOT_PIXEL_MODE,
                    CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY
                )
                Camera2Interop.Extender(videoBuilder).setCaptureRequestOption(
                    CaptureRequest.SHADING_MODE,
                    CaptureRequest.SHADING_MODE_HIGH_QUALITY
                )
                Camera2Interop.Extender(videoBuilder).setCaptureRequestOption(
                    CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE,
                    CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY
                )
                Camera2Interop.Extender(videoBuilder).setCaptureRequestOption(
                    CaptureRequest.TONEMAP_MODE,
                    CaptureRequest.TONEMAP_MODE_HIGH_QUALITY
                )
                val capture = videoBuilder.build()
                val analysis = ImageAnalysis.Builder()
                    .setTargetResolution(Size(320, 240))
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                provider.unbindAll()
                // Preserve native camera colour while computational metering
                // stabilizes exposure and white balance.
                val boundCamera = provider.bindToLifecycle(
                    this, CameraSelector.DEFAULT_BACK_CAMERA, preview, capture, analysis
                )
                camera = boundCamera
                videoCapture = capture
                exposureAnalysis = analysis

                val supported = Recorder.getVideoCapabilities(boundCamera.cameraInfo)
                    .getSupportedQualities(DynamicRange.SDR)
                qualityLabel = when {
                    Quality.FHD in supported -> "FHD"
                    Quality.HD in supported -> "HD"
                    Quality.SD in supported -> "SD"
                    else -> null
                }

                if (boundCamera.cameraInfo.exposureState.isExposureCompensationSupported) {
                    val controller = ExposureStabilityController(
                        boundCamera,
                        ContextCompat.getMainExecutor(this)
                    )
                    exposureControllerRef.set(controller)
                    analysis.setAnalyzer(cameraExecutor, controller)
                } else {
                    exposureControllerRef.set(null)
                    analysis.setAnalyzer(cameraExecutor) { image -> image.close() }
                }
                cameraReady = true
                showReady()
            } catch (e: Exception) {
                cameraReady = false
                showProblem("Camera unavailable: ${e.localizedMessage ?: "unknown error"}")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun toggleRecording() {
        val current = activeRecording
        if (current != null) {
            finishing = true
            statusText = "Finishing video…"
            current.stop()
            return
        }
        val capture = videoCapture
        if (capture == null) {
            showProblem("Camera is still starting. Please wait.")
            return
        }
        if (!canSaveVideos()) {
            showProblem("Storage permission is needed to save videos.")
            permissionLauncher.launch(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE))
            return
        }
        try {
            val name = "AIHDR_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.mp4"
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                if (Build.VERSION.SDK_INT > Build.VERSION_CODES.P) {
                    put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/AIHDRVideo")
                } else {
                    // RELATIVE_PATH does not exist before Android 10.
                    @Suppress("DEPRECATION")
                    put(MediaStore.Video.Media.DATA, File(legacyVideoFolder(), name).absolutePath)
                }
            }
            val output = MediaStoreOutputOptions.Builder(
                contentResolver,
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            ).setContentValues(values).build()

            var pending = capture.output.prepareRecording(this, output)
            val hasAudio = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            if (hasAudio) pending = pending.withAudioEnabled()

            keepScreenOn(true)
            activeRecording = pending.start(ContextCompat.getMainExecutor(this)) { event ->
                when (event) {
                    is VideoRecordEvent.Start -> {
                        recordingState = true
                        statusText = listOfNotNull("Recording", qualityLabel).joinToString(" · ")
                    }
                    is VideoRecordEvent.Finalize -> {
                        recordingState = false
                        activeRecording = null
                        finishing = false
                        keepScreenOn(false)
                        when {
                            !event.hasError() -> {
                                showReady()
                                lastSavedText = "Last video saved to Movies / AIHDRVideo"
                            }
                            wasSavedDespiteError(event) -> {
                                showProblem("Recording stopped early")
                                lastSavedText = "The part recorded so far was saved to Movies / AIHDRVideo"
                            }
                            else -> {
                                showProblem("Recording failed (error ${event.error})")
                                lastSavedText = "The video was not saved."
                            }
                        }
                    }
                    else -> Unit
                }
            }
        } catch (e: Exception) {
            recordingState = false
            finishing = false
            keepScreenOn(false)
            showProblem("Could not start recording: ${e.localizedMessage ?: "unknown error"}")
        }
    }

    @Suppress("DEPRECATION")
    private fun legacyVideoFolder(): File {
        val movies = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES)
        val folder = File(movies, "AIHDRVideo")
        if (!folder.isDirectory && !folder.mkdirs()) throw IOException("could not create the video folder")
        return folder
    }

    /** Leaving the app or filling the storage ends a recording but keeps what was filmed. */
    private fun wasSavedDespiteError(event: VideoRecordEvent.Finalize): Boolean {
        val endedEarly = event.error == VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE ||
            event.error == VideoRecordEvent.Finalize.ERROR_INSUFFICIENT_STORAGE
        return endedEarly &&
            event.outputResults.outputUri != Uri.EMPTY &&
            event.recordingStats.numBytesRecorded > 0L
    }

    fun setPreviewView(view: PreviewView) {
        previewView = view
        previewUseCase?.setSurfaceProvider(view.surfaceProvider)
    }

    override fun onDestroy() {
        activeRecording?.stop()
        exposureAnalysis?.clearAnalyzer()
        exposureControllerRef.set(null)
        cameraExecutor.shutdown()
        super.onDestroy()
    }
}

@Composable
private fun VideoCameraScreen(
    isRecording: Boolean,
    status: String,
    savedInfo: String,
    permissionMessage: String?,
    showStatus: Boolean,
    canRecord: Boolean,
    qualityLabel: String?,
    onRecordClick: () -> Unit,
    onPermissionClick: () -> Unit
) {
    val context = LocalContext.current
    Surface(modifier = Modifier.fillMaxSize(), color = Color.Black) {
        Box(Modifier.fillMaxSize()) {
            AndroidView(
                factory = { ctx ->
                    PreviewView(ctx).also {
                        it.scaleType = PreviewView.ScaleType.FIT_CENTER
                        it.implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                    }
                },
                update = { view ->
                    (context as? MainActivity)?.setPreviewView(view)
                },
                modifier = Modifier.fillMaxSize()
            )

            // Restrained top scrim keeps controls legible without covering the scene.
            Box(
                Modifier.fillMaxWidth().height(150.dp).align(Alignment.TopCenter)
                    .background(Brush.verticalGradient(listOf(Color(0xB8000000), Color.Transparent)))
            )
            Row(
                Modifier.align(Alignment.TopCenter).fillMaxWidth()
                    .padding(start = 20.dp, end = 20.dp, top = 24.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        "FIELDLIGHT",
                        color = Color.White,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 2.4.sp
                    )
                    Text(
                        "VIDEO CAMERA",
                        color = Color(0xFFD0D0D0),
                        fontSize = 9.sp,
                        letterSpacing = 2.sp
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                    modifier = Modifier
                        .background(Color(0x66000000), RoundedCornerShape(22.dp))
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                ) {
                    Box(
                        Modifier.size(7.dp).background(
                            when {
                                isRecording -> Color(0xFFFF5148)
                                canRecord -> Color(0xFF76D7A0)
                                else -> Color(0xFF9E9E9E)
                            },
                            CircleShape
                        )
                    )
                    Text(
                        when {
                            isRecording -> "RECORDING"
                            canRecord -> "READY"
                            else -> "NOT READY"
                        },
                        color = Color.White,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = 1.sp
                    )
                }
            }

            // Compact capture information, not fake controls.
            Row(
                Modifier.align(Alignment.TopCenter).padding(top = 91.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                listOfNotNull(qualityLabel, "50 Hz").forEach { label ->
                    Text(
                        label,
                        color = Color.White,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Medium,
                        letterSpacing = 0.7.sp,
                        modifier = Modifier
                            .background(Color(0x66000000), RoundedCornerShape(8.dp))
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                    )
                }
            }

            Column(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            listOf(Color.Transparent, Color(0xD9000000), Color(0xF2050607))
                        )
                    )
                    .padding(start = 22.dp, end = 22.dp, top = 54.dp, bottom = 28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(13.dp)
            ) {
                Text(
                    if (isRecording || showStatus) status else "NATURAL VIDEO  ·  AUTO EXPOSURE",
                    color = if (isRecording || showStatus) Color(0xFFFF8A80) else Color(0xFFE2E2E2),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    letterSpacing = 1.1.sp
                )
                Button(
                    onClick = onRecordClick,
                    enabled = permissionMessage == null && canRecord,
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFFF4F4F4),
                        contentColor = Color.Black,
                        disabledContainerColor = Color(0xFF666666)
                    ),
                    modifier = Modifier.size(78.dp)
                ) {
                    Box(
                        Modifier.size(if (isRecording) 27.dp else 58.dp)
                            .background(
                                if (isRecording) Color(0xFFE84B43) else Color(0xFFF4F4F4),
                                if (isRecording) RoundedCornerShape(7.dp) else CircleShape
                            )
                    )
                }
                Text(
                    if (isRecording) "STOP" else "TAP TO RECORD",
                    color = Color.White,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 1.8.sp
                )
                Text(
                    savedInfo,
                    color = Color(0xFFBDBDBD),
                    fontSize = 10.sp
                )
                if (permissionMessage != null) {
                    Text(
                        permissionMessage,
                        color = Color.White,
                        fontSize = 12.sp
                    )
                    Button(onClick = onPermissionClick) { Text("Grant camera permission") }
                }
            }

            if (isRecording) {
                Row(
                    Modifier.align(Alignment.TopEnd).padding(top = 145.dp, end = 20.dp)
                        .background(Color(0xAA000000), RoundedCornerShape(18.dp))
                        .padding(horizontal = 11.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp)
                ) {
                    Box(Modifier.size(7.dp).background(Color(0xFFFF5148), CircleShape))
                    Text("REC", color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

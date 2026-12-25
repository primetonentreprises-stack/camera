package com.fieldlight.aihdrvideo

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.util.Range
import android.util.Size
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.OrientationEventListener
import android.view.Surface as DisplaySurface
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.AspectRatio
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.DynamicRange
import androidx.camera.core.ExtendableBuilder
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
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
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import kotlin.math.abs
import kotlinx.coroutines.delay

@OptIn(ExperimentalCamera2Interop::class)
class MainActivity : ComponentActivity() {
    private var videoCapture: VideoCapture<Recorder>? = null
    private var activeRecording: Recording? = null
    private var camera: Camera? = null
    private var previewView: PreviewView? = null
    private var previewUseCase: Preview? = null

    private var recordingState by mutableStateOf(false)
    private var statusText by mutableStateOf("Starting camera…")
    private var lastSavedText by mutableStateOf("Videos save to Movies / AIHDRVideo")
    private var permissionText by mutableStateOf<String?>(null)
    private var cameraReady by mutableStateOf(false)
    private var finishing by mutableStateOf(false)
    private var showStatus by mutableStateOf(true)
    private var qualityLabel by mutableStateOf<String?>(null)
    private var lookOn by mutableStateOf(true)
    private var lookAvailable by mutableStateOf(true)
    private var stabilized by mutableStateOf(false)
    private var phoneInfo by mutableStateOf("")

    private var engine: VideoEngine? = null
    private var videoSize by mutableStateOf<Size?>(null)
    private var smallerVideo = false
    private var shrinkWhenIdle = false
    private val light = LightReading()
    private val lightCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult
        ) = light.update(
            result.get(CaptureResult.SENSOR_SENSITIVITY),
            result.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST),
            result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
        )
    }

    // The screen is locked to portrait, so tell the recorder which way the phone
    // is held. Otherwise videos filmed sideways play back rotated.
    private val orientationListener by lazy {
        object : OrientationEventListener(this) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN || activeRecording != null) return
                val rotation = when (orientation) {
                    in 60..120 -> DisplaySurface.ROTATION_270
                    in 240..300 -> DisplaySurface.ROTATION_90
                    in 0..30, in 330..359 -> DisplaySurface.ROTATION_0
                    else -> return
                }
                videoCapture?.let { if (it.targetRotation != rotation) it.targetRotation = rotation }
            }
        }
    }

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
                    stabilized = stabilized,
                    lookOn = lookOn,
                    lookAvailable = lookAvailable,
                    phoneInfo = phoneInfo,
                    loadReport = { describeLoad() },
                    onLookClick = { toggleLook() },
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

    /** Turns the phone's own sharpening off where it allows that. */
    private fun edgeMode(info: CameraInfo): Int {
        val modes = Camera2CameraInfo.from(info)
            .getCameraCharacteristic(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)
        return if (modes?.contains(CaptureRequest.EDGE_MODE_OFF) == true) CaptureRequest.EDGE_MODE_OFF
        else CaptureRequest.EDGE_MODE_FAST
    }

    /** A steady 30 frames per second, allowing 24 in dim light where offered. */
    private fun steadyFrameRate(info: CameraInfo): Range<Int>? =
        info.supportedFrameRateRanges
            .filter { it.upper == 30 && it.lower >= 24 }
            .minByOrNull { it.lower }

    private fun <T> requestCaptureQuality(
        builder: ExtendableBuilder<T>, edgeMode: Int, info: CameraInfo
    ) {
        // Asked of the camera directly. Asked through CameraX, a frame rate can make it
        // choose a smaller picture.
        steadyFrameRate(info)?.let {
            Camera2Interop.Extender(builder)
                .setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it)
        }
        // FAST modes never slow the camera down. The HIGH_QUALITY ones may, and
        // their noise removal smears texture into flat patches.
        Camera2Interop.Extender(builder)
            // Kenya uses 50 Hz mains lighting; this reduces light flicker.
            .setCaptureRequestOption(
                CaptureRequest.CONTROL_AE_ANTIBANDING_MODE,
                CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_50HZ
            )
            .setCaptureRequestOption(CaptureRequest.EDGE_MODE, edgeMode)
            .setCaptureRequestOption(
                CaptureRequest.NOISE_REDUCTION_MODE,
                CaptureRequest.NOISE_REDUCTION_MODE_FAST
            )
            .setCaptureRequestOption(
                CaptureRequest.HOT_PIXEL_MODE,
                CaptureRequest.HOT_PIXEL_MODE_FAST
            )
            .setCaptureRequestOption(
                CaptureRequest.SHADING_MODE,
                CaptureRequest.SHADING_MODE_FAST
            )
            .setCaptureRequestOption(
                CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE,
                CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_FAST
            )
            .setCaptureRequestOption(
                CaptureRequest.TONEMAP_MODE,
                CaptureRequest.TONEMAP_MODE_FAST
            )
    }

    /** Stops the camera and starts it again with the requested features. */
    private fun bindCamera(
        provider: ProcessCameraProvider,
        info: CameraInfo,
        withLook: Boolean,
        stabilize: Boolean
    ): Camera {
        provider.unbindAll()
        releaseEngine()

        val previewStabilization = stabilize &&
            Preview.getPreviewCapabilities(info).isStabilizationSupported
        val edgeMode = edgeMode(info)
        // Tall 9:16, the same shape as the recording.
        val previewBuilder = Preview.Builder().setResolutionSelector(
            ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
                // Offered any 4:3 size, CameraX picks it and crops it down to 9:16,
                // which throws away a good part of the resolution.
                .setResolutionFilter { sizes, _ ->
                    sizes.filter { abs(it.width * 9 - it.height * 16) <= it.width / 2 }.ifEmpty { sizes }
                }
                .setResolutionStrategy(
                    ResolutionStrategy(
                        Size(1920, 1080), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER
                    )
                )
                .build()
        )
        requestCaptureQuality(previewBuilder, edgeMode, info)
        Camera2Interop.Extender(previewBuilder).setSessionCaptureCallback(lightCallback)
        if (previewStabilization) previewBuilder.setPreviewStabilizationEnabled(true)
        val preview = previewBuilder.build()
        previewView?.let { preview.setSurfaceProvider(it.surfaceProvider) }

        val recorder = Recorder.Builder()
            .setAspectRatio(AspectRatio.RATIO_16_9)
            .setQualitySelector(
                QualitySelector.fromOrderedList(
                    if (smallerVideo) listOf(Quality.HD, Quality.SD)
                    else listOf(Quality.FHD, Quality.HD, Quality.SD),
                    FallbackStrategy.lowerQualityOrHigherThan(Quality.SD)
                )
            )
            .build()
        val videoBuilder = VideoCapture.Builder(recorder)
        requestCaptureQuality(videoBuilder, edgeMode, info)
        val videoStabilization = stabilize &&
            Recorder.getVideoCapabilities(info).isStabilizationSupported
        if (videoStabilization) videoBuilder.setVideoStabilizationEnabled(true)
        val capture = videoBuilder.build()

        val group = UseCaseGroup.Builder()
            .addUseCase(preview)
            .addUseCase(capture)
        if (withLook) group.addEffect(createEngine(edgeMode != CaptureRequest.EDGE_MODE_OFF))

        val bound = provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, group.build())
        previewUseCase = preview
        videoCapture = capture
        stabilized = previewStabilization || videoStabilization
        return bound
    }

    private fun createEngine(phoneSharpens: Boolean): VideoEngineEffect {
        lateinit var created: VideoEngine
        // Used by the automated test, whose emulator is too slow to stay at full.
        val holdFull = intent.getBooleanExtra("holdFullProcessing", false)
        created = VideoEngine(
            applicationContext, holdFull, light, phoneSharpens,
            onSize = { size -> runOnUiThread { if (engine === created) showSize(size) } },
            onTooHeavy = { runOnUiThread { if (engine === created) shrinkVideo() } }
        ) {
            runOnUiThread {
                // The graphics chip refused: carry on with the plain camera.
                if (engine === created && !isDestroyed) {
                    lookAvailable = false
                    startCamera()
                }
            }
        }
        created.enabled = lookOn
        engine = created
        return VideoEngineEffect(created)
    }

    /** Names the size really being recorded, not what the phone could do. */
    private fun showSize(size: Size) {
        // Should the camera only offer other shapes, the recording is cropped to 9:16.
        val long = maxOf(size.width, size.height)
        val short = minOf(size.width, size.height)
        val lines = minOf(short, long * 9 / 16)
        videoSize = Size(minOf(long, lines * 16 / 9), lines)
        qualityLabel = when {
            lines >= 1080 -> "FHD"
            lines >= 720 -> "HD"
            else -> "${lines}p"
        }
    }

    /** Last resort when Full HD is too much for the phone; never in the middle of a clip. */
    private fun shrinkVideo() {
        if (smallerVideo) return
        if (activeRecording != null) {
            shrinkWhenIdle = true
            return
        }
        shrinkWhenIdle = false
        smallerVideo = true
        startCamera()
    }

    private fun releaseEngine() {
        engine?.release()
        engine = null
    }

    private fun toggleLook() {
        lookOn = !lookOn
        engine?.enabled = lookOn
    }

    private fun describeLoad(): String {
        val load = engine?.load ?: return "Processing: not available"
        if (!lookOn) return "Processing: off"
        return listOfNotNull(
            videoSize?.let { "Recording size: ${minOf(it.width, it.height)} x ${maxOf(it.width, it.height)}" },
            "Light: ISO ${light.iso}, ${"%.1f".format(light.millis)} ms".takeIf { light.iso > 0 },
            engine?.pictureReport?.ifEmpty { null },
            "Processing: ${load.level.label}",
            "Now: ${load.framesPerSecond} fps, ${load.busyMillis} ms per frame, ${load.droppedPercent}% dropped",
            "Too heavy: ${load.lastDrop}".takeIf { load.lastDrop.isNotEmpty() }
        ).joinToString("\n")
    }

    /** Tries every feature first, then drops what this phone cannot combine. */
    private fun bindBestAvailable(provider: ProcessCameraProvider): Camera {
        val info = CameraSelector.DEFAULT_BACK_CAMERA.filter(provider.availableCameraInfos).first()
        val attempts = listOf(true to true, true to false, false to true, false to false)
            .filter { (look, _) -> lookAvailable || !look }
        var failure: Exception? = null
        for ((look, stabilize) in attempts) {
            try {
                val bound = bindCamera(provider, info, look, stabilize)
                if (!look) lookAvailable = false
                return bound
            } catch (e: Exception) {
                failure = e
            }
        }
        throw failure ?: IllegalStateException("no usable camera")
    }

    private fun describePhone(info: CameraInfo): String {
        val video = Recorder.getVideoCapabilities(info)
        val sdr = video.getSupportedQualities(DynamicRange.SDR)
        fun yesNo(value: Boolean) = if (value) "yes" else "no"
        return listOf(
            "App version ${packageManager.getPackageInfo(packageName, 0).versionName}",
            "${Build.MANUFACTURER} ${Build.MODEL}",
            "Android ${Build.VERSION.RELEASE}",
            "Full HD video: ${yesNo(Quality.FHD in sdr)}, 4K: ${yesNo(Quality.UHD in sdr)}",
            "10-bit HDR video: ${yesNo(DynamicRange.HLG_10_BIT in video.supportedDynamicRanges)}",
            "Phone's own stabilisation: ${yesNo(stabilized)}",
            "Phone sharpening: ${if (edgeMode(info) == CaptureRequest.EDGE_MODE_OFF) "off" else "cannot turn off"}",
            "Frame rate range: ${steadyFrameRate(info)?.let { "${it.lower}-${it.upper}" } ?: "automatic"}"
        ).joinToString("\n")
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val boundCamera = bindBestAvailable(future.get())
                camera = boundCamera
                phoneInfo = describePhone(boundCamera.cameraInfo)

                if (boundCamera.cameraInfo.exposureState.isExposureCompensationSupported) {
                    engine?.exposure =
                        ExposureStabilityController(boundCamera, ContextCompat.getMainExecutor(this))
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
            engine?.load?.recording = true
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
                        engine?.load?.recording = false
                        if (shrinkWhenIdle) shrinkVideo()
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
            engine?.load?.recording = false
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

    override fun onStart() {
        super.onStart()
        if (orientationListener.canDetectOrientation()) orientationListener.enable()
    }

    override fun onStop() {
        orientationListener.disable()
        super.onStop()
    }

    override fun onDestroy() {
        activeRecording?.stop()
        releaseEngine()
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
    stabilized: Boolean,
    lookOn: Boolean,
    lookAvailable: Boolean,
    phoneInfo: String,
    loadReport: () -> String,
    onLookClick: () -> Unit,
    onRecordClick: () -> Unit,
    onPermissionClick: () -> Unit
) {
    val context = LocalContext.current
    var showInfo by remember { mutableStateOf(false) }
    var liveLoad by remember { mutableStateOf("") }
    LaunchedEffect(showInfo) {
        while (showInfo) {
            liveLoad = loadReport()
            delay(1000)
        }
    }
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
                Modifier.fillMaxWidth().height(190.dp).align(Alignment.TopCenter)
                    .background(Brush.verticalGradient(listOf(Color(0xB8000000), Color.Transparent)))
            )
            Row(
                Modifier.align(Alignment.TopCenter).fillMaxWidth()
                    .statusBarsPadding()
                    .padding(start = 20.dp, end = 20.dp, top = 8.dp),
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
                Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 64.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                listOfNotNull(qualityLabel, "50 Hz", if (stabilized) "STEADY" else null).forEach { label ->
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
                Text(
                    "INFO",
                    color = Color.White,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Medium,
                    letterSpacing = 0.7.sp,
                    modifier = Modifier
                        .background(Color(0x99000000), RoundedCornerShape(8.dp))
                        .clickable { showInfo = !showInfo }
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                )
            }
            if (showInfo) {
                Text(
                    if (phoneInfo.isEmpty()) "Camera is still starting"
                    else "$phoneInfo\n$liveLoad",
                    color = Color.White,
                    fontSize = 14.sp,
                    lineHeight = 19.sp,
                    modifier = Modifier.align(Alignment.Center)
                        .background(Color(0xE6000000), RoundedCornerShape(14.dp))
                        .clickable { showInfo = false }
                        .padding(horizontal = 22.dp, vertical = 18.dp)
                )
            }

            Column(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            listOf(Color.Transparent, Color(0x66000000), Color(0x99000000))
                        )
                    )
                    .navigationBarsPadding()
                    .padding(start = 22.dp, end = 22.dp, top = 54.dp, bottom = 12.dp),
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
                Text(
                    when {
                        !lookAvailable -> "SMART VIDEO NOT AVAILABLE"
                        lookOn -> "SMART VIDEO ON"
                        else -> "SMART VIDEO OFF"
                    },
                    color = if (lookOn && lookAvailable) Color.Black else Color.White,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 1.sp,
                    modifier = Modifier
                        .background(
                            if (lookOn && lookAvailable) Color(0xFFFFD54F) else Color(0x66000000),
                            RoundedCornerShape(18.dp)
                        )
                        .clickable(enabled = lookAvailable, onClick = onLookClick)
                        .padding(horizontal = 16.dp, vertical = 10.dp)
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
                    Modifier.align(Alignment.TopEnd).statusBarsPadding().padding(top = 108.dp, end = 20.dp)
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

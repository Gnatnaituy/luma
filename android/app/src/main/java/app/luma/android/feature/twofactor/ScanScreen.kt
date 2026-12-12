package app.luma.android.feature.twofactor

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.luma.android.R
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.ui.graphics.Color
import app.luma.android.core.ui.LumaCard
import app.luma.android.core.ui.LumaTopAction
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 两步验证扫码页（feature/twofactor）：
 *
 * - CameraX Preview + ImageAnalysis + zxing `MultiFormatReader`（仅 QR_CODE）解析载荷，
 *   解析成功把载荷文本回传给 [onPayload]（解析/校验在表单页完成）；
 * - 相机权限被拒、相机不可用或用户主动选择「手动粘贴」时，显示
 *   手动粘贴入口（TextField + 解析）。
 *
 * 只提供 @Composable，Activity 路由由整合代理挂载。
 */
@Composable
fun TwoFactorScanScreen(
    onPayload: (String) -> Unit,
    onCancel: () -> Unit,
) {
    val context = LocalContext.current
    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted -> hasCameraPermission = granted }

    // 手动粘贴入口：权限被拒、相机不可用或用户主动选择。
    var manualMode by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        if (!hasCameraPermission) {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    if (hasCameraPermission && !manualMode) {
        CameraScanContent(
            onPayload = onPayload,
            onManual = { manualMode = true },
            onCancel = onCancel,
        )
    } else {
        ManualPasteContent(
            permissionDenied = !hasCameraPermission,
            onPayload = onPayload,
            onCancel = onCancel,
        )
    }
}

// MARK: - 相机取景

@Composable
private fun CameraScanContent(
    onPayload: (String) -> Unit,
    onManual: () -> Unit,
    onCancel: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val delivered = remember { AtomicBoolean(false) }
    var cameraProvider by remember { mutableStateOf<ProcessCameraProvider?>(null) }
    val analyzerExecutor: ExecutorService = remember { Executors.newSingleThreadExecutor() }

    DisposableEffect(Unit) {
        onDispose {
            analyzerExecutor.shutdown()
            cameraProvider?.unbindAll()
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { viewContext ->
                PreviewView(viewContext).apply {
                    scaleType = PreviewView.ScaleType.FILL_CENTER
                }
            },
            update = { view ->
                val provider = cameraProvider
                if (provider != null) return@AndroidView
                val future = ProcessCameraProvider.getInstance(view.context)
                future.addListener(
                    {
                        try {
                            val bound = future.get()
                            cameraProvider = bound
                            val preview = Preview.Builder().build()
                            preview.setSurfaceProvider(view.surfaceProvider)
                            val analysis = ImageAnalysis.Builder()
                                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                                .build()
                            analysis.setAnalyzer(
                                analyzerExecutor,
                                QrCodeAnalyzer { payload ->
                                    if (delivered.compareAndSet(false, true)) {
                                        view.post { onPayload(payload) }
                                    }
                                },
                            )
                            bound.unbindAll()
                            bound.bindToLifecycle(
                                lifecycleOwner,
                                CameraSelector.DEFAULT_BACK_CAMERA,
                                preview,
                                analysis,
                            )
                        } catch (e: Exception) {
                            // 相机被占用或设备无相机：回退手动粘贴。
                            if (delivered.compareAndSet(false, true)) {
                                view.post { onManual() }
                            }
                        }
                    },
                    ContextCompat.getMainExecutor(view.context),
                )
            },
        )

        Row(
            modifier = Modifier
                .align(Alignment.TopStart)
                .statusBarsPadding()
                .padding(start = 20.dp, end = 20.dp, top = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Surface(
                shape = CircleShape,
                color = Color(0x66000000),
            ) {
                IconButton(onClick = onCancel, modifier = Modifier.size(44.dp)) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = stringResource(R.string.twofactor_cancel),
                        tint = Color.White,
                    )
                }
            }
            Surface(
                shape = RoundedCornerShape(50),
                color = Color(0x66000000),
            ) {
                Text(
                    text = stringResource(R.string.twofactor_scan_qr),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
        }

        Surface(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(top = 76.dp),
            shape = RoundedCornerShape(50),
            color = Color(0x66000000),
        ) {
            Text(
                text = stringResource(R.string.twofactor_scan_hint),
                style = MaterialTheme.typography.bodySmall,
                color = Color.White,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
            )
        }

        Row(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(bottom = 28.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Button(onClick = onManual) {
                Text(stringResource(R.string.twofactor_scan_manual_entry))
            }
            OutlinedButton(
                onClick = onCancel,
                colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White),
                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.55f)),
            ) {
                Text(stringResource(R.string.twofactor_cancel))
            }
        }
    }
}

// MARK: - 手动粘贴

@Composable
private fun ManualPasteContent(
    permissionDenied: Boolean,
    onPayload: (String) -> Unit,
    onCancel: () -> Unit,
) {
    var text by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .navigationBarsPadding(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(start = 20.dp, end = 20.dp, top = 6.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            LumaTopAction(
                icon = Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = stringResource(R.string.twofactor_cancel),
                onClick = onCancel,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.twofactor_scan_qr),
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onBackground,
                )
                Text(
                    text = stringResource(R.string.twofactor_scan_manual_entry),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        LumaCard(
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
            contentPadding = 20.dp,
        ) {
            Text(
                text = stringResource(
                    if (permissionDenied) {
                        R.string.twofactor_scan_permission_hint
                    } else {
                        R.string.twofactor_scan_camera_unavailable
                    },
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(14.dp))
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.twofactor_paste_link)) },
                placeholder = { Text(stringResource(R.string.twofactor_link_placeholder)) },
                minLines = 3,
                shape = MaterialTheme.shapes.small,
            )
            Spacer(modifier = Modifier.height(14.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(onClick = onCancel, modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.twofactor_cancel))
                }
                Button(
                    onClick = { onPayload(text.trim()) },
                    enabled = text.isNotBlank(),
                    modifier = Modifier.weight(1f),
                ) {
                    Text(stringResource(R.string.twofactor_scan_manual_parse))
                }
            }
        }
    }
}

// MARK: - zxing 分析器

/** ImageProxy 分析器：Y 平面 → 亮度矩阵 → zxing 仅按 QR_CODE 解码。 */
private class QrCodeAnalyzer(
    private val onPayload: (String) -> Unit,
) : ImageAnalysis.Analyzer {

    private val reader = MultiFormatReader().apply {
        setHints(mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE)))
    }

    override fun analyze(image: ImageProxy) {
        try {
            val payload = decode(image)
            if (payload != null) onPayload(payload)
        } finally {
            image.close()
        }
    }

    private fun decode(image: ImageProxy): String? {
        val rotated = luminanceBytes(image) ?: return null
        val source = PlanarYUVLuminanceSource(
            rotated.data,
            rotated.width,
            rotated.height,
            0,
            0,
            rotated.width,
            rotated.height,
            false,
        )
        val result = try {
            reader.decodeWithState(BinaryBitmap(HybridBinarizer(source)))
        } catch (e: Exception) {
            null
        } finally {
            reader.reset()
        }
        return result?.text?.trim()?.takeIf { it.isNotEmpty() }
    }

    /** 取 Y 平面并按 rotationDegrees 旋转为正向画面。 */
    private fun luminanceBytes(image: ImageProxy): RotatedLuminance? {
        val plane = image.planes.firstOrNull() ?: return null
        if (plane.pixelStride != 1) return null
        val width = image.width
        val height = image.height
        val rowStride = plane.rowStride
        val buffer = plane.buffer
        val data = ByteArray(width * height)
        for (row in 0 until height) {
            if (buffer.remaining() < width) return null
            buffer.get(data, row * width, width)
            val padding = rowStride - width
            if (padding > 0 && buffer.remaining() >= padding) {
                buffer.position(buffer.position() + padding)
            }
        }
        return rotate(data, width, height, image.imageInfo.rotationDegrees)
    }

    private data class RotatedLuminance(val data: ByteArray, val width: Int, val height: Int)

    /** 顺时针旋转 0/90/180/270 度，使二维码在预览方向上立正。 */
    private fun rotate(data: ByteArray, width: Int, height: Int, degrees: Int): RotatedLuminance {
        if (degrees != 90 && degrees != 180 && degrees != 270) {
            return RotatedLuminance(data, width, height)
        }
        return when (degrees) {
            90 -> {
                val out = ByteArray(width * height)
                val outWidth = height
                val outHeight = width
                for (row in 0 until outHeight) {
                    for (col in 0 until outWidth) {
                        // dst(r, c) = src(H - 1 - c, r)
                        out[row * outWidth + col] = data[(height - 1 - col) * width + row]
                    }
                }
                RotatedLuminance(out, outWidth, outHeight)
            }
            180 -> {
                val out = ByteArray(width * height)
                for (row in 0 until height) {
                    for (col in 0 until width) {
                        out[row * width + col] = data[(height - 1 - row) * width + (width - 1 - col)]
                    }
                }
                RotatedLuminance(out, width, height)
            }
            else -> {
                val out = ByteArray(width * height)
                val outWidth = height
                val outHeight = width
                for (row in 0 until outHeight) {
                    for (col in 0 until outWidth) {
                        // 270°（即逆时针 90°）：dst(r, c) = src(c, W - 1 - r)
                        out[row * outWidth + col] = data[col * width + (width - 1 - row)]
                    }
                }
                RotatedLuminance(out, outWidth, outHeight)
            }
        }
    }
}

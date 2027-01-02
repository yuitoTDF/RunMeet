package dev.runmeet

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.journeyapps.barcodescanner.BarcodeCallback
import com.journeyapps.barcodescanner.BarcodeResult
import com.journeyapps.barcodescanner.DecoratedBarcodeView
import com.journeyapps.barcodescanner.DefaultDecoderFactory
import kotlin.math.max

class ScanActivity : ComponentActivity() {
    companion object {
        const val EXTRA_QR_RESULT = "qr_result"
    }

    private var barcodeView: DecoratedBarcodeView? = null
    private var hasPermission by mutableStateOf(false)
    private var torchOn by mutableStateOf(false)
    private var hasFlash by mutableStateOf(false)
    private var tipText by mutableStateOf("")
    private var finished = false

    private val requestCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasPermission = granted
        if (granted) barcodeView?.resume() else tipText = "未获得相机权限，可从相册选择二维码"
    }

    private val pickImage = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@registerForActivityResult
        runCatching {
            val raw = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
                ?: error("无法读取图片")
            val scale = max(1, max(raw.width, raw.height) / 1280)
            val bmp = if (scale > 1) {
                android.graphics.Bitmap.createScaledBitmap(raw, raw.width / scale, raw.height / scale, true)
            } else raw
            val pixels = IntArray(bmp.width * bmp.height)
            bmp.getPixels(pixels, 0, bmp.width, 0, 0, bmp.width, bmp.height)
            val source = RGBLuminanceSource(bmp.width, bmp.height, pixels)
            val text = MultiFormatReader().decode(BinaryBitmap(HybridBinarizer(source))).text.trim()
            if (bmp !== raw) bmp.recycle()
            raw.recycle()
            deliverResult(text)
        }.onFailure {
            tipText = "未识别到会议二维码，请重新选择图片"
        }
    }

    private fun deliverResult(text: String) {
        if (finished) return
        finished = true
        setResult(RESULT_OK, Intent().putExtra(EXTRA_QR_RESULT, text))
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        hasFlash = packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_FLASH)
        hasPermission = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        if (!hasPermission) requestCamera.launch(Manifest.permission.CAMERA)

        setContent {
            RunMeetTheme(inCall = true) {
                ScanScreen()
            }
        }
    }

    @Composable
    private fun ScanScreen() {
        val infinite = rememberInfiniteTransition(label = "scan")
        val progress by infinite.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 2000, easing = LinearEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "beam"
        )

        Box(Modifier.fillMaxSize().background(Night)) {
            if (hasPermission) {
                AndroidView(
                    factory = { ctx ->
                        DecoratedBarcodeView(ctx).apply {
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                            statusView?.visibility = View.GONE
                            viewFinder?.visibility = View.GONE
                            barcodeView.decoderFactory = DefaultDecoderFactory(listOf(BarcodeFormat.QR_CODE))
                            decodeContinuous(object : BarcodeCallback {
                                override fun barcodeResult(result: BarcodeResult?) {
                                    val text = result?.text?.trim().orEmpty()
                                    if (text.isNotEmpty()) deliverResult(text)
                                }
                            })
                            this@ScanActivity.barcodeView = this
                            resume()
                        }
                    },
                    modifier = Modifier.fillMaxSize()
                )
            }

            // Translucent scrim + rounded viewfinder + Mint corner brackets + animated beam
            Canvas(Modifier.fillMaxSize()) {
                val frameSize = minOf(size.width * 0.68f, 272.dp.toPx())
                val left = (size.width - frameSize) / 2f
                val top = (size.height - frameSize) * 0.44f
                val right = left + frameSize
                val bottom = top + frameSize
                val scrim = Color(0x990D0F18)

                // Dark scrim outside viewfinder
                drawRect(scrim, Offset.Zero, Size(size.width, top))
                drawRect(scrim, Offset(0f, bottom), Size(size.width, size.height - bottom))
                drawRect(scrim, Offset(0f, top), Size(left, frameSize))
                drawRect(scrim, Offset(right, top), Size(size.width - right, frameSize))

                // Subtle inner border
                drawRoundRect(
                    color = Color.White.copy(alpha = 0.22f),
                    topLeft = Offset(left, top),
                    size = Size(frameSize, frameSize),
                    cornerRadius = CornerRadius(18.dp.toPx(), 18.dp.toPx()),
                    style = Stroke(width = 1.dp.toPx())
                )

                // 4 Mint corner brackets
                val cornerLen = 24.dp.toPx()
                val strokeW = 3.5.dp.toPx()
                val cap = StrokeCap.Round
                // Top-left
                drawLine(Mint, Offset(left, top + cornerLen), Offset(left, top), strokeW, cap)
                drawLine(Mint, Offset(left, top), Offset(left + cornerLen, top), strokeW, cap)
                // Top-right
                drawLine(Mint, Offset(right - cornerLen, top), Offset(right, top), strokeW, cap)
                drawLine(Mint, Offset(right, top), Offset(right, top + cornerLen), strokeW, cap)
                // Bottom-left
                drawLine(Mint, Offset(left, bottom - cornerLen), Offset(left, bottom), strokeW, cap)
                drawLine(Mint, Offset(left, bottom), Offset(left + cornerLen, bottom), strokeW, cap)
                // Bottom-right
                drawLine(Mint, Offset(right - cornerLen, bottom), Offset(right, bottom), strokeW, cap)
                drawLine(Mint, Offset(right, bottom), Offset(right, bottom - cornerLen), strokeW, cap)

                // Animated laser scan beam
                val beamY = top + 14.dp.toPx() + (frameSize - 28.dp.toPx()) * progress
                drawLine(
                    brush = Brush.horizontalGradient(
                        listOf(Color.Transparent, Mint, Color.Transparent),
                        startX = left + 12.dp.toPx(),
                        endX = right - 12.dp.toPx()
                    ),
                    start = Offset(left + 12.dp.toPx(), beamY),
                    end = Offset(right - 12.dp.toPx(), beamY),
                    strokeWidth = 2.5.dp.toPx(),
                    cap = StrokeCap.Round
                )
            }

            // Top overlay bar: Back + Title + Flashlight
            Row(
                Modifier.fillMaxWidth().safeDrawingPadding().padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                IconButton(
                    onClick = { finish() },
                    modifier = Modifier.size(44.dp).background(Night.copy(alpha = 0.65f), CircleShape)
                        .border(1.dp, Color.White.copy(alpha = 0.16f), CircleShape)
                ) {
                    Symbol(Mark.Close, Color.White, 20.dp)
                }
                Text("扫描会议二维码", color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                if (hasFlash && hasPermission) {
                    TextButton(
                        onClick = {
                            torchOn = !torchOn
                            if (torchOn) barcodeView?.setTorchOn() else barcodeView?.setTorchOff()
                        },
                        modifier = Modifier.background(
                            if (torchOn) Mint else Night.copy(alpha = 0.65f),
                            CircleShape
                        ).border(1.dp, Color.White.copy(alpha = 0.16f), CircleShape),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                    ) {
                        Text(if (torchOn) "关灯" else "手电筒", color = if (torchOn) Ink else Color.White, fontSize = 13.sp)
                    }
                } else {
                    Spacer(Modifier.size(44.dp))
                }
            }

            // Bottom hints + Album QR picker
            Column(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth().safeDrawingPadding()
                    .padding(horizontal = 24.dp, vertical = 32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Text(
                    if (tipText.isNotBlank()) tipText else "将会议邀请二维码放入框内，自动识别加入",
                    color = if (tipText.isNotBlank()) Color(0xFFFFA4AF) else Color.White.copy(alpha = 0.86f),
                    fontSize = 14.sp,
                    textAlign = TextAlign.Center
                )
                Button(
                    onClick = { tipText = ""; pickImage.launch("image/*") },
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Panel.copy(alpha = 0.92f),
                        contentColor = Color.White
                    ),
                    contentPadding = PaddingValues(horizontal = 22.dp, vertical = 13.dp)
                ) {
                    Symbol(Mark.QR, Mint, 19.dp)
                    Spacer(Modifier.width(8.dp))
                    Text("从相册导入二维码", fontSize = 15.sp, fontWeight = FontWeight.Medium)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (hasPermission) barcodeView?.resume()
    }

    override fun onPause() {
        barcodeView?.pause()
        super.onPause()
    }
}

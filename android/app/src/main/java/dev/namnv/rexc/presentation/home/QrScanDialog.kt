package dev.namnv.rexc.presentation.home

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The in-app code scanner, for the QR code `rexc qr` prints on the desktop. ML Kit runs on the
 * device with the model bundled in the APK, so it needs no Google Play Services — a phone
 * without Google services, the usual case on a Chinese ROM, can scan too. The camera belongs
 * to this dialog alone and stops when it closes.
 */
@Composable
internal fun QrScanDialog(onResult: (HostQr) -> Unit, onDismiss: () -> Unit) {
  val context = LocalContext.current
  var granted by remember {
    mutableStateOf(
      ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED,
    )
  }
  val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it }
  LaunchedEffect(Unit) { if (!granted) ask.launch(Manifest.permission.CAMERA) }
  Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
    Box(Modifier.fillMaxSize().background(Color.Black)) {
      if (granted) {
        CameraScanner(onResult)
      } else {
        Column(
          Modifier.fillMaxSize().padding(48.dp),
          horizontalAlignment = Alignment.CenterHorizontally,
          verticalArrangement = Arrangement.Center,
        ) {
          Text(
            "Rexa needs the camera to scan the server's QR code.",
            color = Color.White,
            fontSize = 16.sp,
            textAlign = TextAlign.Center,
          )
          TextButton(onClick = { ask.launch(Manifest.permission.CAMERA) }) { Text("Allow camera") }
        }
      }
      TextButton(onClick = onDismiss, modifier = Modifier.align(Alignment.TopEnd).padding(8.dp)) {
        Text("Close", color = Color.White)
      }
    }
  }
}

/** The live preview and the analyzer behind it; the first code that reads as a server wins. */
@androidx.annotation.OptIn(ExperimentalGetImage::class)
@Composable
private fun CameraScanner(onResult: (HostQr) -> Unit) {
  val context = LocalContext.current
  val lifecycleOwner = LocalLifecycleOwner.current
  val main = ContextCompat.getMainExecutor(context)
  val previewView = remember { PreviewView(context) }
  val found = remember { AtomicBoolean(false) }
  var hint by remember { mutableStateOf<String?>(null) }
  DisposableEffect(Unit) {
    val executor = Executors.newSingleThreadExecutor()
    val scanner = BarcodeScanning.getClient(
      BarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build(),
    )
    val cameraProvider = ProcessCameraProvider.getInstance(context)
    cameraProvider.addListener({
      val provider = cameraProvider.get()
      val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
      val analysis = ImageAnalysis.Builder().setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
      analysis.setAnalyzer(executor) { image ->
        val media = image.image
        if (media == null || found.get()) {
          image.close()
          return@setAnalyzer
        }
        scanner.process(InputImage.fromMediaImage(media, image.imageInfo.rotationDegrees))
          .addOnSuccessListener { codes ->
            val text = codes.firstNotNullOfOrNull { it.rawValue }
            if (text == null || found.get()) return@addOnSuccessListener
            val qr = parseHostQr(text)
            if (qr != null) {
              if (found.compareAndSet(false, true)) onResult(qr)
            } else {
              main.execute { hint = "That code is not a Rex server." }
            }
          }
          .addOnCompleteListener { image.close() }
      }
      provider.unbindAll()
      provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
    }, main)
    onDispose {
      runCatching { cameraProvider.get().unbindAll() }
      scanner.close()
      executor.shutdown()
    }
  }
  Box(Modifier.fillMaxSize()) {
    AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())
    Column(Modifier.align(Alignment.BottomCenter).padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
      Text(hint ?: "Point the camera at the code `rexc qr` prints.", color = Color.White, fontSize = 14.sp)
    }
  }
}

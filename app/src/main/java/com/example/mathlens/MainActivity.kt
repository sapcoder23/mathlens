package com.example.mathlens

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Size
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageProxy
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.math.pow

class MainActivity : ComponentActivity() {
    private lateinit var previewView: PreviewView
    private lateinit var statusText: TextView
    private lateinit var expressionText: TextView
    private lateinit var answerText: TextView
    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private val recognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }
    private val processing = AtomicBoolean(false)
    private var lastResult = ""
    private var lastUpdate = 0L

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startCamera() else statusText.text = "Camera permission is required."
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        previewView = findViewById(R.id.previewView)
        statusText = findViewById(R.id.statusText)
        expressionText = findViewById(R.id.expressionText)
        answerText = findViewById(R.id.answerText)

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED) startCamera()
        else permissionLauncher.launch(Manifest.permission.CAMERA)
    }

    private fun startCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            val provider = providerFuture.get()
            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(previewView.surfaceProvider)
            }
            val analysis = ImageAnalysis.Builder()
                .setTargetResolution(Size(1280, 720))
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
            analysis.setAnalyzer(cameraExecutor) { imageProxy -> analyze(imageProxy) }
            try {
                provider.unbindAll()
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
                statusText.text = "LIVE SCANNING · Keep the equation in the green frame"
            } catch (e: Exception) {
                statusText.text = "Could not start camera: ${e.localizedMessage}"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    @OptIn(ExperimentalGetImage::class)
    private fun analyze(proxy: ImageProxy) {
        val now = System.currentTimeMillis()
        if (!processing.compareAndSet(false, true) || now - lastUpdate < 650) {
            proxy.close()
            return
        }
        val mediaImage = proxy.image
        if (mediaImage == null) {
            processing.set(false); proxy.close(); return
        }
        val image = InputImage.fromMediaImage(mediaImage, proxy.imageInfo.rotationDegrees)
        recognizer.process(image)
            .addOnSuccessListener { result ->
                // Always expose OCR output, even when it is not a valid calculation.
                // This makes it possible to tell whether the camera/OCR or parser is failing.
                val candidates = result.textBlocks.flatMap { block -> block.lines.map { it.text } }
                val rawText = candidates.joinToString(" | ").ifBlank { "No text detected yet — move closer or improve lighting." }

                var matchedExpression: String? = null
                var matchedAnswer: String? = null
                for (candidate in candidates) {
                    val evaluated = ExpressionSolver.evaluateOcr(candidate)
                    if (evaluated != null) {
                        matchedExpression = candidate
                        matchedAnswer = evaluated
                        break
                    }
                }

                runOnUiThread {
                    if (matchedExpression != null && matchedAnswer != null) {
                        expressionText.text = matchedExpression
                        answerText.text = matchedAnswer
                        statusText.text = "LIVE RESULT · Check the recognised expression"
                    } else {
                        expressionText.text = rawText
                        answerText.text = "—"
                        statusText.text = if (candidates.isEmpty()) {
                            "SCANNING · No text detected. Move closer and improve lighting."
                        } else {
                            "TEXT DETECTED · No supported calculation found"
                        }
                    }
                }
                lastUpdate = System.currentTimeMillis()
            }
            .addOnFailureListener { error ->
                runOnUiThread {
                    statusText.text = "OCR ERROR: ${error.localizedMessage ?: "Unknown recognition error"}"
                    expressionText.text = "Recognition failed"
                    answerText.text = "—"
                }
                lastUpdate = System.currentTimeMillis()
            }
            .addOnCompleteListener {
                processing.set(false)
                proxy.close()
            }
    }

    override fun onDestroy() {
        super.onDestroy()
        recognizer.close()
        cameraExecutor.shutdown()
    }
}

/** Small safe arithmetic parser. It never evaluates arbitrary Kotlin/Java code. */
private object ExpressionSolver {
    fun evaluateOcr(raw: String): String? {
        val cleaned = raw.lowercase()
            .replace("×", "*").replace("x", "*").replace("÷", "/")
            .replace("−", "-").replace("–", "-")
            .replace("²", "^2").replace("³", "^3")
            .replace("√", "sqrt")
            .replace(" ", "")
            .replace(",", ".")
            .replace("=", "")
        if (cleaned.length !in 3..80) return null
        if (!cleaned.any { it in "+-*/^" }) return null
        return try {
            val parser = Parser(cleaned)
            val value = parser.parse()
            if (!value.isFinite()) null else format(value)
        } catch (_: Exception) { null }
    }

    private fun format(value: Double): String {
        if (abs(value - value.toLong().toDouble()) < 1e-10 && abs(value) < 1e15)
            return "%,d".format(value.toLong())
        return "%.10g".format(value)
    }

    private class Parser(private val s: String) {
        private var i = 0
        fun parse(): Double {
            val v = expression()
            if (i != s.length) error("Unexpected input")
            return v
        }
        private fun expression(): Double {
            var v = term()
            while (i < s.length && (s[i] == '+' || s[i] == '-')) {
                val op = s[i++]; val rhs = term()
                v = if (op == '+') v + rhs else v - rhs
            }
            return v
        }
        private fun term(): Double {
            var v = power()
            while (i < s.length && (s[i] == '*' || s[i] == '/')) {
                val op = s[i++]; val rhs = power()
                if (op == '/' && rhs == 0.0) error("Division by zero")
                v = if (op == '*') v * rhs else v / rhs
            }
            return v
        }
        private fun power(): Double {
            var v = unary()
            if (i < s.length && s[i] == '^') { i++; v = v.pow(power()) }
            return v
        }
        private fun unary(): Double {
            if (i < s.length && s[i] == '+') { i++; return unary() }
            if (i < s.length && s[i] == '-') { i++; return -unary() }
            if (s.startsWith("sqrt", i)) {
                i += 4
                val n = if (i < s.length && s[i] == '(') {
                    i++; val x = expression(); expect(')'); x
                } else number()
                if (n < 0) error("Negative square root")
                return sqrt(n)
            }
            if (i < s.length && s[i] == '(') {
                i++; val v = expression(); expect(')'); return v
            }
            return number()
        }
        private fun number(): Double {
            val start = i
            while (i < s.length && (s[i].isDigit() || s[i] == '.')) i++
            if (start == i) error("Number expected")
            return s.substring(start, i).toDouble()
        }
        private fun expect(c: Char) { if (i >= s.length || s[i++] != c) error("Expected $c") }
    }
}

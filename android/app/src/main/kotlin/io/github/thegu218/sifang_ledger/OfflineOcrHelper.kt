package io.github.thegu218.sifang_ledger

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import java.io.File

/**
 * 纯本地离线中文 OCR 引擎封装（Google ML Kit Bundled 模型，零网络请求）
 */
object OfflineOcrHelper {
    private val recognizer: TextRecognizer by lazy {
        TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    }

    /**
     * 识别内存中的截图位图；识别完毕后立即回收释放 Bitmap，绝不落盘、绝不存相册
     */
    fun recognizeBitmapAndRecycle(
        bitmap: Bitmap,
        onComplete: (text: String, elapsedMs: Long) -> Unit,
        onError: (String) -> Unit,
    ) {
        val start = SystemClock.elapsedRealtime()
        val image = InputImage.fromBitmap(bitmap, 0)
        recognizer.process(image)
            .addOnSuccessListener { visionText ->
                val elapsed = SystemClock.elapsedRealtime() - start
                val sb = StringBuilder()
                for (block in visionText.textBlocks) {
                    for (line in block.lines) {
                        val lineText = line.text.trim()
                        if (lineText.isNotEmpty()) {
                            sb.append(lineText).append('\n')
                        }
                    }
                }
                safeRecycle(bitmap)
                onComplete(sb.toString().trim(), elapsed)
            }
            .addOnFailureListener { e ->
                safeRecycle(bitmap)
                onError(e.message ?: "离线 OCR 识别失败")
            }
    }

    /**
     * 识别本地图片文件（用于半自动截屏识图与相册实测，自动按分辨率缩放防大图内存溢出）
     */
    fun recognizeImageFile(
        filePath: String,
        onComplete: (text: String, elapsedMs: Long) -> Unit,
        onError: (String) -> Unit,
    ) {
        val file = File(filePath)
        if (!file.exists()) {
            onError("图片文件不存在")
            return
        }

        val bitmap = decodeScaledBitmap(filePath, maxDimension = 1600)
        if (bitmap == null) {
            onError("无法解码所选图片")
            return
        }
        recognizeBitmapAndRecycle(bitmap, onComplete, onError)
    }

    private fun decodeScaledBitmap(path: String, maxDimension: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sampleSize = 1
        while (bounds.outWidth / sampleSize > maxDimension ||
            bounds.outHeight / sampleSize > maxDimension
        ) {
            sampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeFile(path, decodeOpts)
    }

    private fun safeRecycle(bitmap: Bitmap) {
        if (!bitmap.isRecycled) {
            bitmap.recycle()
        }
    }
}

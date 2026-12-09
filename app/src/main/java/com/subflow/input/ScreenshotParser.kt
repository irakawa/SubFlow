package com.subflow.input

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

// ML Kit OCR over a screenshot. bitmap gets recycled right after to keep memory down.
object ScreenshotParser {

    suspend fun extractText(context: Context, uri: Uri): String {
        val bitmap = withContext(Dispatchers.IO) { loadBitmap(context, uri) } ?: return ""
        return recognize(bitmap, recycleAfter = true)
    }

    private const val MAX_EDGE_PX = 2560

    private fun loadBitmap(context: Context, uri: Uri): Bitmap? = try {
        val source = ImageDecoder.createSource(context.contentResolver, uri)
        ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            decoder.isMutableRequired = false
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val longest = maxOf(info.size.width, info.size.height)
            if (longest > MAX_EDGE_PX) decoder.setTargetSampleSize((longest + MAX_EDGE_PX - 1) / MAX_EDGE_PX)
        }
    } catch (e: Exception) {
        try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            val longest = maxOf(bounds.outWidth, bounds.outHeight)
            val sample = if (longest > MAX_EDGE_PX) (longest + MAX_EDGE_PX - 1) / MAX_EDGE_PX else 1
            context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
            }
        } catch (e2: Exception) {
            null
        }
    }

    private suspend fun recognize(bitmap: Bitmap, recycleAfter: Boolean = false): String =
        suspendCancellableCoroutine { cont ->
            val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            val image = InputImage.fromBitmap(bitmap, 0)
            recognizer.process(image)
                .addOnSuccessListener { result ->
                    if (cont.isActive) cont.resume(result.text)
                }
                .addOnFailureListener {
                    if (cont.isActive) cont.resume("")
                }
                .addOnCompleteListener {
                    recognizer.close() // prevent native resource leak
                    if (recycleAfter) bitmap.recycle()
                }
        }
}

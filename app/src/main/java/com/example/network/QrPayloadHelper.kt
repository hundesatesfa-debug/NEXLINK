package com.example.network

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import java.net.URLEncoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

data class ParsedJoinPayload(
  val sessionCode: String,
  val serverUrl: String? = null,
)

object QrPayloadHelper {
  private val json = Json { ignoreUnknownKeys = true }
  private val codeRegex = Regex("^[A-Z0-9]{4,10}$")

  fun encodeJoinUri(sessionCode: String, serverUrl: String?): String {
    val cleanCode = sessionCode.trim().uppercase()
    val cleanServer = serverUrl?.trim().orEmpty()
    return if (cleanServer.isNotBlank()) {
      val encoded = URLEncoder.encode(cleanServer, "UTF-8")
      "nexlink://join?code=$cleanCode&server=$encoded"
    } else {
      "nexlink://join?code=$cleanCode"
    }
  }

  fun parseScannedText(raw: String): ParsedJoinPayload? {
    val text = raw.trim()
    if (text.isBlank()) return null

    if (text.startsWith("nexlink://", ignoreCase = true)) {
      val uri = runCatching { Uri.parse(text) }.getOrNull()
      val code = uri?.getQueryParameter("code")?.trim()?.uppercase().orEmpty()
      val server = uri?.getQueryParameter("server")?.trim()?.takeIf { it.isNotBlank() }
      if (codeRegex.matches(code)) {
        return ParsedJoinPayload(sessionCode = code, serverUrl = server)
      }
    }

    if (text.startsWith("{")) {
      val parsed =
        runCatching {
          val obj = json.parseToJsonElement(text).jsonObject
          val code = obj["code"]?.jsonPrimitive?.content?.trim()?.uppercase().orEmpty()
          val server = obj["server"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotBlank() }
          if (codeRegex.matches(code)) ParsedJoinPayload(code, server) else null
        }.getOrNull()
      if (parsed != null) return parsed
    }

    val upper = text.uppercase()
    if (codeRegex.matches(upper)) {
      return ParsedJoinPayload(sessionCode = upper)
    }

    // Extract code=... query fragment if present in another URI form
    val match = Regex("code=([A-Za-z0-9]{4,10})", RegexOption.IGNORE_CASE).find(text)
    if (match != null) {
      return ParsedJoinPayload(sessionCode = match.groupValues[1].uppercase())
    }
    return null
  }

  fun generateQrBitmap(content: String, sizePx: Int = 512): Bitmap? =
    runCatching {
      val hints = mapOf(EncodeHintType.MARGIN to 1)
      val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
      val bmp = Bitmap.createBitmap(matrix.width, matrix.height, Bitmap.Config.ARGB_8888)
      for (x in 0 until matrix.width) {
        for (y in 0 until matrix.height) {
          bmp.setPixel(x, y, if (matrix[x, y]) Color.BLACK else Color.WHITE)
        }
      }
      bmp
    }.getOrNull()
}

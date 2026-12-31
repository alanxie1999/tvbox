package com.tvbox.app.domain

/**
 * On-demand OCR model pack for the smart marquee mask. The base APK ships
 * no OCR engine; the first time smart mode is enabled the pack for the
 * device ABI (plugin dex + Tesseract native libs + language data) is
 * downloaded from the project's GitHub release and verified by SHA-256.
 */
data class OcrModelPack(
    val abi: String,
    val fileName: String,
    val sizeBytes: Long,
    val sha256: String,
) {
    val downloadUrl: String
        get() = "https://github.com/alanxie1999/tvbox/releases/download/" +
            "$OCR_MODEL_RELEASE_TAG/$fileName"
    val sizeMb: String get() = "%.1f".format(sizeBytes / 1024.0 / 1024.0)
}

const val OCR_MODEL_RELEASE_TAG = "v1.5.17"
const val OCR_MODEL_VERSION = 1

val OCR_MODEL_PACKS = listOf(
    OcrModelPack(
        abi = "arm64-v8a",
        fileName = "ocr-model-arm64-v8a.zip",
        sizeBytes = 6_917_224L,
        sha256 = "0b0b410096363625c85beae069cd1c83fccb7d19efeaa18bbe6f83ff75b84cdf",
    ),
    OcrModelPack(
        abi = "armeabi-v7a",
        fileName = "ocr-model-armeabi-v7a.zip",
        sizeBytes = 6_621_381L,
        sha256 = "936316ce05ae2ae595f0b13f6b9a474d09f9c46fc6a6f6b4cceb55c99c916407",
    ),
)

/** First supported ABI in the device's preference order, or null. */
fun selectOcrModelPack(supportedAbis: List<String>): OcrModelPack? =
    supportedAbis.firstNotNullOfOrNull { abi -> OCR_MODEL_PACKS.firstOrNull { it.abi == abi } }

sealed interface OcrModelState {
    data object NotDownloaded : OcrModelState
    data class Downloading(val progressPercent: Int) : OcrModelState
    data object Verifying : OcrModelState
    data object Ready : OcrModelState
    data class Failed(val message: String) : OcrModelState
    data object Unsupported : OcrModelState
}

fun OcrModelState.displayText(pack: OcrModelPack?): String = when (this) {
    OcrModelState.NotDownloaded ->
        if (pack != null) {
            "智能识别模型未下载（约 ${pack.sizeMb} MB），点击下载"
        } else {
            "智能识别模型未下载，点击下载"
        }
    is OcrModelState.Downloading -> "正在下载识别模型… $progressPercent%"
    OcrModelState.Verifying -> "正在校验识别模型…"
    OcrModelState.Ready -> "智能识别模型已就绪"
    is OcrModelState.Failed -> "下载失败，点击重试"
    OcrModelState.Unsupported -> "此设备不支持智能识别"
}

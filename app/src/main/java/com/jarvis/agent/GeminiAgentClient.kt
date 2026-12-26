package com.jarvis.agent

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

enum class AgentAction {
    TAP,
    LONG_PRESS,
    SWIPE,
    TYPE,
    BACK,
    HOME,
    RECENTS,
    OPEN_APP,
    WAIT,
    CONFIRM,
    DONE,
    FAIL;

    companion object {
        fun fromString(raw: String?): AgentAction {
            return entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: FAIL
        }
    }
}

data class AgentDecision(
    val dusunce: String,
    val sesliBilgi: String?,
    val aksiyon: AgentAction,
    val x: Int?,
    val y: Int?,
    val x2: Int?,
    val y2: Int?,
    val sureMs: Long,
    val metin: String?,
    val onayMesaji: String?
)

class GeminiAgentClient(
    private val context: Context,
    private val voiceManager: VoiceManager,
    private val modelName: String = DEFAULT_MODEL_NAME
) {

    companion object {
        const val DEFAULT_MODEL_NAME = "gemini-2.5-flash"
        const val MAX_STEPS = 15
        const val ACTION_SETTLE_DELAY_MS = 1200L
        const val MAX_HISTORY_ENTRIES = 5

        private const val PREFS_FILE_NAME = "jarvis_encrypted_prefs"
        private const val KEY_GEMINI_API = "gemini_api_key"
        private const val JSON_MEDIA_TYPE = "application/json; charset=utf-8"

        const val SYSTEM_INSTRUCTION =
            "Sen J.A.R.V.I.S. tarzında çalışan bir mobil ekran kontrol asistanısın. " +
                "Kullanıcıya 'Efendim' diye hitap et. Zeki, sakin, pratik ol. " +
                "Sesli bildirimlerin en fazla 1-2 cümle, akıcı Türkçe ve Markdown/emoji olmadan düz metin olsun. " +
                "Kritik finansal işlem, mesaj gönderme veya silme öncesi mutlaka CONFIRM aksiyonu kullan."

        private fun getEncryptedPrefs(context: Context): SharedPreferences {
            val masterKey = MasterKey.Builder(context.applicationContext)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()

            return EncryptedSharedPreferences.create(
                context.applicationContext,
                PREFS_FILE_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        }

        fun saveApiKey(context: Context, apiKey: String) {
            getEncryptedPrefs(context).edit()
                .putString(KEY_GEMINI_API, apiKey.trim())
                .apply()
        }

        fun loadApiKey(context: Context): String {
            return getEncryptedPrefs(context).getString(KEY_GEMINI_API, "").orEmpty().trim()
        }

        fun clearApiKey(context: Context) {
            getEncryptedPrefs(context).edit().remove(KEY_GEMINI_API).apply()
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var activeJob: Job? = null

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(40, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()

    fun isTaskRunning(): Boolean = activeJob?.isActive == true

    fun startGoal(goal: String) {
        val cleanedGoal = goal.trim()
        if (cleanedGoal.isEmpty()) return

        emergencyStop(silent = true)

        activeJob = scope.launch {
            runAutonomousLoop(cleanedGoal)
        }
    }

    fun emergencyStop(silent: Boolean = false) {
        activeJob?.cancel()
        activeJob = null
        JarvisAccessibilityService.instance?.cancelPendingActions()
        FloatingHudService.dismissConfirmationIfShowing()
        voiceManager.stopSpeaking()
        FloatingHudService.updateState(
            FloatingHudService.HudState.IDLE,
            if (silent) "Hazır" else "Acil durduruldu"
        )
        if (!silent) {
            voiceManager.speak("Anlaşıldı Efendim, tüm işlemler durduruldu.")
        }
    }

    fun shutdown() {
        emergencyStop(silent = true)
        scope.cancel()
    }

    /**
     * GÖR -> DÜŞÜN -> DOKUN otonom döngüsü (maksimum 15 adım).
     */
    private suspend fun runAutonomousLoop(goal: String) {
        val apiKey = loadApiKey(context)
        if (apiKey.isEmpty()) {
            FloatingHudService.updateState(FloatingHudService.HudState.IDLE, "API anahtarı eksik")
            voiceManager.speak("Efendim, önce ayarlardan Gemini API anahtarınızı girmeniz gerekiyor.")
            return
        }

        val accessibility = JarvisAccessibilityService.instance
        if (accessibility == null) {
            FloatingHudService.updateState(FloatingHudService.HudState.IDLE, "Erişilebilirlik kapalı")
            voiceManager.speak("Efendim, erişilebilirlik servisi aktif değil.")
            return
        }

        val screenCapture = ScreenCaptureService.instance
        if (screenCapture == null || !screenCapture.hasActiveProjection()) {
            FloatingHudService.updateState(FloatingHudService.HudState.IDLE, "Ekran yakalama kapalı")
            voiceManager.speak("Efendim, ekran yakalama izni başlatılmamış.")
            return
        }

        accessibility.resetAbortFlag()
        val recentSteps = ArrayDeque<String>(MAX_HISTORY_ENTRIES)
        var userApprovedLastConfirmation = false

        try {
            for (step in 1..MAX_STEPS) {
                if (!scope.isActive) return

                // A) GÖRME (ÇİFT KATMANLI OKUMA)
                FloatingHudService.updateState(
                    FloatingHudService.HudState.ANALYZING,
                    "Adım $step/$MAX_STEPS: Ekran analiz ediliyor..."
                )

                val uiTreeJson = withContext(Dispatchers.Default) {
                    accessibility.captureSimplifiedUiTreeJson()
                }

                val capturedScreen = screenCapture.captureScreen { hide ->
                    FloatingHudService.setOverlayTemporarilyHidden(hide)
                }

                if (capturedScreen == null) {
                    FloatingHudService.updateState(FloatingHudService.HudState.IDLE, "Görüntü alınamadı")
                    voiceManager.speak("Efendim, ekran görüntüsü alınamadığı için görevi durdurdum.")
                    return
                }

                // B) DÜŞÜNME (GEMINI MULTIMODAL FLASH)
                val decision = withContext(Dispatchers.IO) {
                    requestNextDecision(
                        apiKey = apiKey,
                        goal = goal,
                        step = step,
                        captured = capturedScreen,
                        uiTreeJson = uiTreeJson,
                        recentSteps = recentSteps.toList(),
                        confirmationJustApproved = userApprovedLastConfirmation
                    )
                }
                userApprovedLastConfirmation = false

                decision.sesliBilgi?.takeIf { it.isNotBlank() }?.let { speech ->
                    voiceManager.speak(speech)
                }

                // C) EYLEM (ACTION EXECUTION)
                when (decision.aksiyon) {
                    AgentAction.DONE -> {
                        FloatingHudService.updateState(
                            FloatingHudService.HudState.IDLE,
                            "Görev tamamlandı"
                        )
                        if (decision.sesliBilgi.isNullOrBlank()) {
                            voiceManager.speak("Görev tamamlandı Efendim.")
                        }
                        return
                    }

                    AgentAction.FAIL -> {
                        FloatingHudService.updateState(
                            FloatingHudService.HudState.IDLE,
                            "Görev durduruldu"
                        )
                        if (decision.sesliBilgi.isNullOrBlank()) {
                            voiceManager.speak("Efendim, bu adımı tamamlayamadım.")
                        }
                        return
                    }

                    AgentAction.CONFIRM -> {
                        val promptText = decision.onayMesaji?.takeIf { it.isNotBlank() }
                            ?: "Bu kritik işlemi onaylıyor musunuz?"
                        FloatingHudService.updateState(
                            FloatingHudService.HudState.IDLE,
                            "Onay bekleniyor..."
                        )
                        voiceManager.speak("Efendim, devam etmeden önce onayınız gerekiyor. $promptText")

                        val approved = FloatingHudService.requestUserConfirmation(promptText)
                        if (!approved) {
                            FloatingHudService.updateState(
                                FloatingHudService.HudState.IDLE,
                                "İşlem iptal edildi"
                            )
                            voiceManager.speak("Anlaşıldı Efendim, işlemi iptal ettim.")
                            return
                        }

                        userApprovedLastConfirmation = true
                        recordStep(recentSteps, "Adım $step: CONFIRM onaylandı ($promptText)")

                        // Eğer model aynı yanıtta dokunulacak koordinatı da verdiyse doğrudan uygula
                        if (decision.x != null && decision.y != null) {
                            FloatingHudService.updateState(
                                FloatingHudService.HudState.ACTING,
                                "Onaylanan işlem uygulanıyor..."
                            )
                            accessibility.tap(decision.x.toFloat(), decision.y.toFloat())
                            delay(ACTION_SETTLE_DELAY_MS)
                        }
                        continue
                    }

                    else -> {
                        val summary = executeAction(accessibility, decision, step)
                        recordStep(recentSteps, summary)
                        delay(ACTION_SETTLE_DELAY_MS)
                    }
                }
            }

            // Maksimum 15 adım güvenlik limiti
            FloatingHudService.updateState(
                FloatingHudService.HudState.IDLE,
                "15 adım sınırına ulaşıldı"
            )
            voiceManager.speak("Efendim, 15 adım güvenlik sınırına ulaştım ve görevi durdurdum.")
        } catch (_: CancellationException) {
            FloatingHudService.updateState(FloatingHudService.HudState.IDLE, "Durduruldu")
        } catch (ex: Exception) {
            FloatingHudService.updateState(
                FloatingHudService.HudState.IDLE,
                "Hata: ${ex.message?.take(36) ?: "Bağlantı hatası"}"
            )
            voiceManager.speak("Efendim, bir bağlantı hatası oluştu. Lütfen tekrar deneyin.")
        }
    }

    private suspend fun executeAction(
        accessibility: JarvisAccessibilityService,
        decision: AgentDecision,
        step: Int
    ): String {
        return when (decision.aksiyon) {
            AgentAction.TAP -> {
                val x = decision.x?.toFloat() ?: return "Adım $step: TAP eksik koordinat"
                val y = decision.y?.toFloat() ?: return "Adım $step: TAP eksik koordinat"
                FloatingHudService.updateState(
                    FloatingHudService.HudState.ACTING,
                    decision.sesliBilgi ?: "Dokunuluyor (${decision.x}, ${decision.y})..."
                )
                accessibility.tap(x, y)
                "Adım $step: TAP (${decision.x}, ${decision.y}) - ${decision.dusunce.take(60)}"
            }

            AgentAction.LONG_PRESS -> {
                val x = decision.x?.toFloat() ?: return "Adım $step: LONG_PRESS eksik koordinat"
                val y = decision.y?.toFloat() ?: return "Adım $step: LONG_PRESS eksik koordinat"
                FloatingHudService.updateState(
                    FloatingHudService.HudState.ACTING,
                    decision.sesliBilgi ?: "Uzun basılıyor..."
                )
                accessibility.longPress(x, y, decision.sureMs.coerceAtLeast(600L))
                "Adım $step: LONG_PRESS (${decision.x}, ${decision.y})"
            }

            AgentAction.SWIPE -> {
                val x1 = decision.x?.toFloat() ?: 540f
                val y1 = decision.y?.toFloat() ?: 1600f
                val x2 = decision.x2?.toFloat() ?: 540f
                val y2 = decision.y2?.toFloat() ?: 600f
                FloatingHudService.updateState(
                    FloatingHudService.HudState.ACTING,
                    decision.sesliBilgi ?: "Ekran kaydırılıyor..."
                )
                accessibility.swipe(x1, y1, x2, y2, decision.sureMs)
                "Adım $step: SWIPE (${x1.toInt()},${y1.toInt()})->(${x2.toInt()},${y2.toInt()})"
            }

            AgentAction.TYPE -> {
                val text = decision.metin.orEmpty()
                FloatingHudService.updateState(
                    FloatingHudService.HudState.ACTING,
                    decision.sesliBilgi ?: "Metin yazılıyor..."
                )
                accessibility.typeText(decision.x?.toFloat(), decision.y?.toFloat(), text)
                "Adım $step: TYPE '$text'"
            }

            AgentAction.BACK -> {
                FloatingHudService.updateState(FloatingHudService.HudState.ACTING, "Geri gidiliyor...")
                accessibility.pressBack()
                "Adım $step: BACK"
            }

            AgentAction.HOME -> {
                FloatingHudService.updateState(FloatingHudService.HudState.ACTING, "Ana ekrana dönülüyor...")
                accessibility.pressHome()
                "Adım $step: HOME"
            }

            AgentAction.RECENTS -> {
                FloatingHudService.updateState(FloatingHudService.HudState.ACTING, "Son uygulamalar açılıyor...")
                accessibility.pressRecents()
                "Adım $step: RECENTS"
            }

            AgentAction.OPEN_APP -> {
                val target = decision.metin.orEmpty()
                FloatingHudService.updateState(
                    FloatingHudService.HudState.ACTING,
                    decision.sesliBilgi ?: "$target açılıyor..."
                )
                val opened = accessibility.openApp(target)
                "Adım $step: OPEN_APP '$target' (başarı=$opened)"
            }

            AgentAction.WAIT -> {
                FloatingHudService.updateState(FloatingHudService.HudState.ANALYZING, "Bekleniyor...")
                delay(decision.sureMs.coerceIn(500L, 4000L))
                "Adım $step: WAIT ${decision.sureMs}ms"
            }

            AgentAction.CONFIRM, AgentAction.DONE, AgentAction.FAIL -> "Adım $step: ${decision.aksiyon}"
        }
    }

    private fun recordStep(history: ArrayDeque<String>, entry: String) {
        if (history.size >= MAX_HISTORY_ENTRIES) {
            history.removeFirst()
        }
        history.addLast(entry)
    }

    private fun requestNextDecision(
        apiKey: String,
        goal: String,
        step: Int,
        captured: CapturedScreen,
        uiTreeJson: String,
        recentSteps: List<String>,
        confirmationJustApproved: Boolean
    ): AgentDecision {
        val historyBlock = if (recentSteps.isEmpty()) {
            "Henüz adım yapılmadı."
        } else {
            recentSteps.joinToString("\n")
        }

        val approvalNote = if (confirmationJustApproved) {
            "\nNOT: Kullanıcı az önce kritik işlem için ONAY verdi. Artık onaylanan işlemi tamamlayabilirsin."
        } else {
            ""
        }

        val userPrompt = """
            Ana Hedef: $goal
            Mevcut Adım: $step / $MAX_STEPS
            Ekran Çözünürlüğü: ${captured.screenWidth} x ${captured.screenHeight} piksel (Tüm x, y koordinatlarını bu piksel uzayında ver).
            Son 5 Adım Özeti:
            $historyBlock$approvalNote

            Aktif Pencere UI Ağacı (JSON):
            $uiTreeJson

            Göreve devam etmek için sıradaki tek aksiyonu kesin JSON şemasıyla döndür.
            Kritik işlemler (para transferi, satın alma, mesaj/e-posta gönderme tuşuna basma, dosya silme, şifre/ayar değiştirme) öncesinde mutlaka aksiyon="CONFIRM" döndür ve onay_mesaji alanını doldur.
        """.trimIndent()

        val requestPayload = JSONObject().apply {
            put(
                "systemInstruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", SYSTEM_INSTRUCTION))
                )
            )
            put(
                "contents",
                JSONArray().put(
                    JSONObject().apply {
                        put("role", "user")
                        put(
                            "parts",
                            JSONArray().apply {
                                put(
                                    JSONObject().put(
                                        "inlineData",
                                        JSONObject().apply {
                                            put("mimeType", "image/jpeg")
                                            put("data", captured.base64Jpeg)
                                        }
                                    )
                                )
                                put(JSONObject().put("text", userPrompt))
                            }
                        )
                    }
                )
            )
            put(
                "generationConfig",
                JSONObject().apply {
                    put("temperature", 0.1)
                    put("responseMimeType", "application/json")
                    put("responseSchema", buildResponseSchema())
                }
            )
        }

        val url = "https://generativelanguage.googleapis.com/v1beta/models/$modelName:generateContent?key=$apiKey"
        val request = Request.Builder()
            .url(url)
            .post(requestPayload.toString().toRequestBody(JSON_MEDIA_TYPE.toMediaType()))
            .build()

        httpClient.newCall(request).execute().use { response ->
            val rawBody = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IOException("Gemini API HTTP ${response.code}: ${rawBody.take(180)}")
            }

            val rootJson = JSONObject(rawBody)
            val textResponse = rootJson
                .getJSONArray("candidates")
                .getJSONObject(0)
                .getJSONObject("content")
                .getJSONArray("parts")
                .getJSONObject(0)
                .getString("text")

            return parseAgentDecision(textResponse)
        }
    }

    private fun buildResponseSchema(): JSONObject {
        return JSONObject().apply {
            put("type", "OBJECT")
            put(
                "properties",
                JSONObject().apply {
                    put("dusunce", JSONObject().put("type", "STRING"))
                    put("sesli_bilgi", JSONObject().put("type", "STRING").put("nullable", true))
                    put(
                        "aksiyon",
                        JSONObject().apply {
                            put("type", "STRING")
                            put(
                                "enum",
                                JSONArray(AgentAction.entries.map { it.name })
                            )
                        }
                    )
                    put("x", JSONObject().put("type", "INTEGER").put("nullable", true))
                    put("y", JSONObject().put("type", "INTEGER").put("nullable", true))
                    put("x2", JSONObject().put("type", "INTEGER").put("nullable", true))
                    put("y2", JSONObject().put("type", "INTEGER").put("nullable", true))
                    put("sure_ms", JSONObject().put("type", "INTEGER").put("nullable", true))
                    put("metin", JSONObject().put("type", "STRING").put("nullable", true))
                    put("onay_mesaji", JSONObject().put("type", "STRING").put("nullable", true))
                }
            )
            put("required", JSONArray(listOf("dusunce", "aksiyon")))
        }
    }

    private fun parseAgentDecision(rawJson: String): AgentDecision {
        val cleaned = rawJson.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()

        val obj = JSONObject(cleaned)

        fun optNullableInt(key: String): Int? =
            if (obj.isNull(key) || !obj.has(key)) null else obj.optInt(key)

        fun optNullableString(key: String): String? =
            if (obj.isNull(key) || !obj.has(key)) null else obj.optString(key).takeIf { it.isNotBlank() }

        return AgentDecision(
            dusunce = obj.optString("dusunce", ""),
            sesliBilgi = optNullableString("sesli_bilgi"),
            aksiyon = AgentAction.fromString(obj.optString("aksiyon")),
            x = optNullableInt("x"),
            y = optNullableInt("y"),
            x2 = optNullableInt("x2"),
            y2 = optNullableInt("y2"),
            sureMs = obj.optLong("sure_ms", 300L).coerceAtLeast(100L),
            metin = optNullableString("metin"),
            onayMesaji = optNullableString("onay_mesaji")
        )
    }
}

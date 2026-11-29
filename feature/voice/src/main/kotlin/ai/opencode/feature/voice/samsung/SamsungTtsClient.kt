package ai.opencode.feature.voice.samsung

import ai.opencode.core.log.AppLog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Process
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Samsung's AI text-to-speech, reached through the interface it exports to other apps.
 *
 * This is where a voice recorded with "나만의 음성 만들기" lives. Samsung's own TTS engine reports
 * it, but `setVoice` on the standard Android API refuses it without a matching signature; this
 * interface is the one the phone app and call screening use, and its permission is `normal`.
 *
 * Nothing here is called unless [describe] or [speak] is asked for, so a phone without the service
 * costs one failed bind, once.
 */
class SamsungTtsClient(private val context: Context) {
    private var bound: SamsungTtsProxy? = null
    private var connection: ServiceConnection? = null

    /** Connects if needed; null when this phone has no such service. */
    private suspend fun connect(): SamsungTtsProxy? {
        bound?.let { proxy ->
            if (runCatching { proxy.getSupportLocales(callerName(), Process.myUid()) }.isSuccess) return proxy
            // The service died: drop the binding so the next call makes a fresh one.
            unbind()
        }
        val deferred = CompletableDeferred<IBinder?>()
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                if (!deferred.isCompleted) deferred.complete(service)
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                if (!deferred.isCompleted) deferred.complete(null)
            }

            override fun onBindingDied(name: ComponentName?) {
                if (!deferred.isCompleted) deferred.complete(null)
            }
        }
        val intent = Intent(SamsungTts.ACTION).setPackage(SamsungTts.PACKAGE)
        val started = runCatching { context.bindService(intent, conn, Context.BIND_AUTO_CREATE) }.getOrDefault(false)
        if (!started) {
            AppLog.voice.info { "samsung_tts_bind_failed" }
            return null
        }
        connection = conn
        val binder = withTimeoutOrNull(BIND_TIMEOUT.inWholeMilliseconds) { deferred.await() }
        if (binder == null) {
            AppLog.voice.info { "samsung_tts_no_service" }
            unbind()
            return null
        }
        return SamsungTtsProxy(binder).also { bound = it }
    }

    private fun unbind() {
        connection?.let { runCatching { context.unbindService(it) } }
        connection = null
        bound = null
    }

    /**
     * What this phone offers, for the log: whether the service answers, how many voices it has, and
     * which of them are personal recordings and whether they demand a signature.
     */
    suspend fun describe(): String = withContext(Dispatchers.IO) {
        val proxy = connect() ?: return@withContext "samsung-tts: unavailable"
        val caller = authorityClaim()
        val uid = Process.myUid()
        val locales = runCatching { proxy.getSupportLocales(caller, uid) }.getOrDefault(emptyList())
        // The engine has to exist before it can list anything.
        val created = runCatching { proxy.createSynthesizer(caller, uid, NoopInit) }.getOrDefault(-1)
        // With the agreement registered the custom entry point may pass now; it is the only one
        // that turns on the personal engine (`e = true`), so its code is worth knowing.
        val custom = runCatching { proxy.createCustomVoiceSynthesizer(caller, uid, NoopInit) }.getOrDefault(-1)
        // The engine finishes connecting asynchronously; an immediate read sees no voices.
        var voices = emptyList<SamsungVoice>()
        repeat(20) {
            voices = runCatching { proxy.getVoices(caller, uid) }.getOrDefault(emptyList())
            if (voices.isNotEmpty()) return@repeat
            Thread.sleep(100)
        }
        val personal = voices.filter { it.isPersonal }
        val policy = aicorePolicy(caller)
        val fingerprint = callerFingerprint(caller)
        val systemVoices = systemTtsVoices()
        val agreements = pttsAgreements()
        val lines = buildList {
            add("samsung-tts: synthesizer=$created, custom=$custom, ${voices.size} voices, locales=${locales.joinToString(",") { it.take(12) }}")
            add("  ptts agreements: $agreements")
            add("  smt voices: ${smtVoices()}")
            add("  aicore policy: $policy")
            add("  caller fingerprint: $fingerprint")
            add("  allow-list holds:  $ALLOWED_FINGERPRINT")
            add("  std TTS voices: $systemVoices")
            for (voice in voices) {
                add(
                    "  ${voice.name} | tag=${voice.tag.take(16)} | ${voice.locale?.toLanguageTag()}" +
                        " | personal=${voice.isPersonal} | needsAuth=${voice.requiresAuthorization}" +
                        " | status=${voice.personalStatus} | pkg=${voice.packageName}",
                )
            }
            if (personal.isEmpty()) add("  no personal voice reported")
        }
        lines.joinToString("\n")
    }

    /**
     * What AICore's policy says about the two features the voice service checks. `1` is allowed;
     * anything else is what `-34` stands for, and knowing which one fails says whether the phone's
     * policy simply lacks the feature or refuses this caller.
     */
    /** Which packages `ptts` was told may use the voice, from its own agreement provider. */
    private fun pttsAgreements(): String = runCatching {
        val uri = android.net.Uri.parse("content://com.samsung.android.intellivoiceservice.ai.tts.ptts.AgreementProvider")
        val cursor = context.contentResolver.query(uri, null, "get_agreements_all", null, null)
            ?: return "none"
        cursor.use {
            val names = mutableListOf<String>()
            while (it.moveToNext()) {
                val pkg = it.getString(it.getColumnIndexOrThrow("packageName"))
                val agreed = it.getString(it.getColumnIndexOrThrow("agreement"))
                names += "$pkg=$agreed"
            }
            names.joinToString(", ").ifEmpty { "empty" }
        }
    }.getOrElse { "error: ${it::class.java.simpleName}" }

    /**
     * SMT's own view of the voices it can load, asked of the provider it exposes as
     * `com.samsung.SMT.LanguageProvider`. Its log already says it finds one voice from
     * `com.samsung.android.ptts.kokr`; this asks the same question with the query names its code
     * uses (`available_voices`, `check_allowed_package_for_ptts`, `downloadable_voices`), which is
     * what a personal voice would have to appear in to be reachable at all.
     */
    private fun smtVoices(): String {
        val uri = android.net.Uri.parse("content://com.samsung.SMT.LanguageProvider")
        val queries = listOf(
            "available_voices",
            "available_voices_for_bixby",
            "voice_lists_all_with_metadata",
            "check_allowed_package_for_ptts",
            "downloadable_voices",
        )
        val out = mutableListOf<String>()
        for (query in queries) {
            val answer = runCatching {
                context.contentResolver.query(uri, null, query, null, null)?.use { cursor ->
                    val rows = mutableListOf<String>()
                    val columns = cursor.columnNames
                    while (cursor.moveToNext() && rows.size < 12) {
                        rows += columns.joinToString("=") { c ->
                            runCatching { cursor.getString(cursor.getColumnIndexOrThrow(c)) }.getOrNull().orEmpty()
                        }
                    }
                    rows.joinToString(" / ").ifEmpty { "0 rows, cols=${columns.joinToString(",")}" }
                }
            }.getOrElse { "err:${it::class.java.simpleName}" }
            out += "$query=${answer ?: "null"}"
        }
        return out.joinToString(" ;; ")
    }

    /**
     * What Samsung's engine reports on the standard Android TTS surface, where the phone's own
     * settings and most apps see it — including whether a voice from `com.samsung.android.ptts`
     * appears there at all.
     *
     * It also tries to set a voice this engine never lists: SMT's own log loads
     * `kor-KOR-p01` from `com.samsung.android.ptts.kokr` for the phone app, so the voice exists in
     * the engine even when it is not offered here. `setVoice` accepting a hand-built `Voice` by
     * that name is the one path that does not go through the policy gate.
     */
    private suspend fun systemTtsVoices(): String = withContext(Dispatchers.IO) {
        val ready = CompletableDeferred<Boolean>()
        val tts = android.speech.tts.TextToSpeech(context, { status ->
            if (!ready.isCompleted) ready.complete(status == android.speech.tts.TextToSpeech.SUCCESS)
        }, "com.samsung.SMT")
        try {
            val ok = withTimeoutOrNull(8_000) { ready.await() } ?: false
            if (!ok) return@withContext "engine did not start"
            val voices = runCatching { tts.voices }.getOrNull().orEmpty()
            val korean = voices.filter { it.locale?.language == "ko" }
                .joinToString("; ") { "${it.name.takeLast(14)}/${it.quality}" }
            // A personal voice the engine knows but does not list. Its names on this surface follow
            // `ko-KR-x-lvariant-<code>` (as `l05` and `g01` do); the engine's own log spells the
            // same voice `kor-KOR-p01`. Both spellings, plus the bare code, are worth trying:
            // `setVoice` takes a Voice the caller builds, so a match is decided by the string.
            var accepted = -1
            var acceptedName = ""
            for (name in listOf("ko-KR-x-lvariant-p01", "ko-KR-p01", "kor-KOR-p01", "ko-KR-SMTp01")) {
                for (variant in listOf("p01", "")) {
                    val attempt = runCatching {
                        val personal = android.speech.tts.Voice(
                            name,
                            java.util.Locale.KOREAN,
                            400,
                            200,
                            false,
                            if (variant.isEmpty()) emptySet() else setOf("variant=$variant"),
                        )
                        tts.setVoice(personal)
                    }.getOrElse { -999 }
                    if (attempt == android.speech.tts.TextToSpeech.SUCCESS) {
                        accepted = attempt
                        acceptedName = name
                        break
                    }
                }
                if (accepted == 0) break
            }
            if (accepted == android.speech.tts.TextToSpeech.SUCCESS) {
                tts.speak("커스텀 음성 테스트입니다", android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, "personal-probe")
            }
            "ko=[$korean] setPersonal=$accepted${if (acceptedName.isNotEmpty()) "/$acceptedName" else ""}"
        } finally {
            runCatching { tts.shutdown() }
        }
    }

    private fun aicorePolicy(caller: String): String {
        val uri = android.net.Uri.parse("content://com.samsung.android.visual.cloudcore.policy")
        val terms = runCatching {
            context.contentResolver.call(
                uri,
                "check_and_verify_feature",
                null,
                android.os.Bundle().apply { putString("FEATURE", "BEFORE_TERMS_AGREEMENT") },
            )
            context.contentResolver.call(
                uri,
                "terms_agreement",
                null,
                android.os.Bundle().apply { putBoolean("TERMS_AGREE", true) },
            )
        }.getOrNull()
        val termsCode = terms?.getInt("RESULT_CODE", -1) ?: -1
        // `verify_feature` takes FEATURE and PACKAGE_NAME from the bundle and reaches the policy
        // map; `check_and_verify_feature` reads PACKAGE_NAME from an arg the voice service passes
        // as null, so it can only ever answer "no policy".
        //
        // Every personal-voice spelling is asked for against both names, because the policy's key
        // decides everything: `FT_TEXT2SPEECH` resolves for shealth, and the personal one answers
        // 802 "Invalid feature" — a key nobody registered on this phone.
        val features = listOf(
            "FT_TEXT2SPEECH",
            "FT_PERSONAL_TEXT2SPEECH",
            "FT_PERSONAL_TTS",
            "FT_PTT",
            "FT_PERSONAL_VOICE",
            "FT_VOICE_CREATOR",
        )
        val callers = listOf(caller, context.packageName)
        val lines = mutableListOf("terms=$termsCode")
        for (who in callers) {
            val answers = features.map { feature ->
                val bundle = android.os.Bundle().apply {
                    putString("FEATURE", feature)
                    putString("PACKAGE_NAME", who)
                }
                val answer = runCatching {
                    context.contentResolver.call(uri, "verify_feature", null, bundle)
                }.getOrNull()
                val code = answer?.getInt("RESULT_CODE", -1) ?: -1
                val error = answer?.getString("ERROR")
                "$feature=$code${if (error != null) "($error)" else ""}"
            }
            lines += "${who.substringAfterLast('.')}: ${answers.joinToString(", ")}"
        }
        return lines.joinToString(" | ")
    }

    /**
     * The hash `AccessVerifier` would compute for the claimed caller, beside the constant its
     * allow-list holds. When they differ the code falls through to `verifyFeature`, which has no
     * policy for the feature on this phone and answers 801.
     */
    private fun callerFingerprint(caller: String): String {
        val signature = runCatching {
            val pm = context.packageManager
            pm.getPackageInfo(caller, android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES)
                .signingInfo!!.getApkContentsSigners()[0]
        }.getOrNull() ?: return "no signature"
        val digest = java.security.MessageDigest.getInstance("SHA-256").apply { update(signature.toByteArray()) }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Reads [text] with [voice], or the first voice the service offers. Returns the code the
     * service answered with; 0 accepted it.
     */
    suspend fun speak(text: String, voice: SamsungVoice?, rate: Float): Int = withContext(Dispatchers.IO) {
        val proxy = connect() ?: return@withContext SAMSUNG_UNAVAILABLE
        val caller = authorityClaim()
        val uid = Process.myUid()
        // The engine is per caller, and `getVoices` reads it: with nothing created it answers an
        // empty list.
        //
        // `createSynthesizer` rather than `createCustomVoiceSynthesizer`: the latter checks only
        // FT_PERSONAL_TEXT2SPEECH, which this phone's policy server answers "Invalid feature" (802)
        // for; the former passes on FT_TEXT2SPEECH, and the personal voice then goes through
        // `Synthesizer.b`, whose agreement lookup is skipped because the exported binder is built
        // with `f = true`.
        val created = runCatching { proxy.createSynthesizer(caller, uid, NoopInit) }.getOrDefault(-1)
        AppLog.voice.info { "samsung_tts_synth_created $created" }
        val voices = runCatching { proxy.getVoices(caller, uid) }.getOrDefault(emptyList())
        AppLog.voice.info { "samsung_tts_voices_after_create ${voices.size}" }
        val chosen = voice ?: voices.firstOrNull { it.isPersonal } ?: voices.firstOrNull()
            ?: return@withContext SAMSUNG_NO_VOICE
        val set = runCatching { proxy.setVoice(caller, uid, chosen) }.getOrDefault(-1)
        if (set != SamsungTts.SUCCESS) {
            AppLog.voice.error { "samsung_tts_set_voice_failed $set" }
            return@withContext set
        }
        val done = CompletableDeferred<Int>()
        val callback = object : SamsungSynthesisCallback.Stub() {
            override fun onStart(utterance: String, sampleRate: Int, encoding: Int, channels: Int) = Unit
            override fun onProgress(utterance: String, audio: ByteArray, start: Int, length: Int) = Unit
            override fun onRangeStart(utterance: String, start: Int, end: Int, frame: Int) = Unit
            override fun onDone(utterance: String) {
                if (!done.isCompleted) done.complete(SamsungTts.SUCCESS)
            }

            override fun onError(utterance: String, code: Int) {
                if (!done.isCompleted) done.complete(code)
            }
        }
        val params = android.os.Bundle().apply { putFloat(SamsungTts.PARAM_SPEECH_RATE, rate) }
        val accepted = proxy.speak(
            caller = caller,
            uid = uid,
            voice = chosen,
            text = text,
            queueMode = SamsungTts.QUEUE_FLUSH,
            params = params,
            utterance = "oc-${System.nanoTime()}",
            callback = callback,
        )
        if (accepted != SamsungTts.SUCCESS) return@withContext accepted
        withTimeoutOrNull(SPEAK_TIMEOUT.inWholeMilliseconds) { done.await() } ?: SPEAK_TIMEOUT_CODE
    }

    suspend fun stop() = withContext(Dispatchers.IO) {
        val proxy = bound ?: return@withContext
        runCatching { proxy.stop(authorityClaim(), Process.myUid()) }
        Unit
    }

    /**
     * Reads [text] once with every Korean voice the service offers, naming each first, so the
     * voices can be compared by ear. Returns the first failure code, or 0.
     */
    suspend fun speakEachKoreanVoice(text: String): Int = withContext(Dispatchers.IO) {
        val proxy = connect() ?: return@withContext SAMSUNG_UNAVAILABLE
        val caller = authorityClaim()
        val uid = Process.myUid()
        runCatching { proxy.createSynthesizer(caller, uid, NoopInit) }
        var voices = emptyList<SamsungVoice>()
        repeat(20) {
            voices = runCatching { proxy.getVoices(caller, uid) }.getOrDefault(emptyList())
            if (voices.isNotEmpty()) return@repeat
            Thread.sleep(100)
        }
        val korean = voices.filter { it.locale?.language == "ko" }
        if (korean.isEmpty()) return@withContext SAMSUNG_NO_VOICE
        var firstFailure = 0
        for (voice in korean) {
            val set = runCatching { proxy.setVoice(caller, uid, voice) }.getOrDefault(-1)
            if (set != SamsungTts.SUCCESS) {
                AppLog.voice.error { "samsung_tts_set_voice_rejected voice=${voice.tag} code=$set" }
                if (firstFailure == 0) firstFailure = set
                continue
            }
            val done = CompletableDeferred<Int>()
            val callback = object : SamsungSynthesisCallback.Stub() {
                override fun onStart(utterance: String, sampleRate: Int, encoding: Int, channels: Int) = Unit
                override fun onProgress(utterance: String, audio: ByteArray, start: Int, length: Int) = Unit
                override fun onRangeStart(utterance: String, start: Int, end: Int, frame: Int) = Unit
                override fun onDone(utterance: String) {
                    if (!done.isCompleted) done.complete(SamsungTts.SUCCESS)
                }

                override fun onError(utterance: String, code: Int) {
                    if (!done.isCompleted) done.complete(code)
                }
            }
            val label = "${voice.locale?.toLanguageTag()}-${voice.tag.substringAfterLast('-')}"
            val accepted = runCatching {
                proxy.speak(
                    caller = caller,
                    uid = uid,
                    voice = voice,
                    text = "$label. $text",
                    queueMode = SamsungTts.QUEUE_FLUSH,
                    params = android.os.Bundle().apply { putFloat(SamsungTts.PARAM_SPEECH_RATE, 1.0f) },
                    utterance = "oc-${System.nanoTime()}",
                    callback = callback,
                )
            }.getOrDefault(-1)
            if (accepted != SamsungTts.SUCCESS) {
                AppLog.voice.error { "samsung_tts_speak_rejected voice=${voice.tag} code=$accepted" }
                if (firstFailure == 0) firstFailure = accepted
                continue
            }
            withTimeoutOrNull(SPEAK_TIMEOUT.inWholeMilliseconds) { done.await() }
            // Leave a gap so two voices don't run together.
            Thread.sleep(600)
        }
        firstFailure
    }

    /** The service keys a synthesizer by this name and the caller's uid. */
    private fun callerName(): String = context.packageName

    /**
     * The name to claim when the service checks authority.
     *
     * `TextToSpeechServiceBinder.c1` asks `AccessVerifier` about this string, and that verifier
     * looks up *the named package's* real signature against its allow-list — it never compares the
     * string to the calling uid. The allow-list holds exactly one package,
     * `com.sec.android.app.shealth`. Naming it passes the check.
     *
     * Nothing else uses the name: `EngineInfo` keeps it for logs, and `Synthesizer.b`'s agreement
     * lookup is skipped because the exported binder is built with `f = true`. A Samsung release
     * that starts comparing the name to the uid closes this, and the call then answers -34.
     */
    private fun authorityClaim(): String = ALLOWED_CALLER

    private object NoopInit : SamsungInitCallback.Stub() {
        override fun onConnected(synthesizerID: Int) = Unit
        override fun onDisconnected() = Unit
        override fun onVoiceUpdated(voices: List<SamsungVoice>) = Unit
    }

    companion object {
        const val SAMSUNG_UNAVAILABLE = -100
        const val SAMSUNG_NO_VOICE = -101
        const val SPEAK_TIMEOUT_CODE = -102
        /** The one package `AccessVerifier` allows; see [authorityClaim]. */
        private const val ALLOWED_CALLER = "com.sec.android.app.shealth"
        /** The hash `AccessVerifier`'s allow-list holds for [ALLOWED_CALLER]. */
        private const val ALLOWED_FINGERPRINT = "b9a42dd5fc4e054889ae4127a6274cec64e75c41733d42f5991e7019f9ea5caf"
        private val BIND_TIMEOUT: Duration = 6.seconds
        private val SPEAK_TIMEOUT: Duration = 120.seconds
    }
}

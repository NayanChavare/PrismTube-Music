package com.music.bitchord.data.innertube

import android.content.Context
import android.os.DeadObjectException
import android.webkit.CookieManager
import androidx.javascriptengine.IsolateStartupParameters
import androidx.javascriptengine.IsolateTerminatedException
import androidx.javascriptengine.JavaScriptIsolate
import androidx.javascriptengine.JavaScriptSandbox
import androidx.javascriptengine.SandboxDeadException
import com.dokar.quickjs.QuickJs
import com.music.bitchord.data.TrackLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.util.concurrent.Executors

/**
 * Runs Morphe's `nsigsolver` JS scripts (`polyfill`, `meriyah`, `astring`, `yt.solver.core`,
 * `yt.solver.wrapper`) inside Android's WebView V8 [JavaScriptSandbox] (with a QuickJS
 * fallback when `JavaScriptSandbox` is unavailable) and persists preprocessed player JS on disk.
 */
class MorpheJsEngineSolver(context: Context) : MorpheJavaScript.ChallengeSolver {

    private val app = context.applicationContext
    private val jsDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val json = Json { ignoreUnknownKeys = true }

    private var v8Sandbox: JavaScriptSandbox? = null
    private var v8Isolate: JavaScriptIsolate? = null
    private var libsLoaded = false
    private var loadedPlayerHash: String? = null

    private var quickJs: QuickJs? = null
    private var quickLibsLoaded = false
    private var quickLoadedHash: String? = null
    private val idleScope = CoroutineScope(jsDispatcher + SupervisorJob())
    private val solveMutex = Mutex()
    private var idleCloseJob: Job? = null
    private var activeSolves = 0
    @Volatile
    private var v8UnsupportedPlayerHash: String? = null

    private fun scheduleIdleClose() {
        idleCloseJob?.cancel()
        idleCloseJob = idleScope.launch {
            delay(IDLE_CLOSE_MS)
            if (activeSolves == 0) closeIdleRuntimes()
        }
    }

    override fun trimMemory(aggressive: Boolean) {
        idleScope.launch {
            if (activeSolves == 0) {
                idleCloseJob?.cancel()
                idleCloseJob = null
                closeIdleRuntimes()
            }
        }
    }

    private fun closeV8Runtime() {
        try { v8Isolate?.close() } catch (_: Throwable) {}
        v8Isolate = null
        libsLoaded = false
        loadedPlayerHash = null
        try { v8Sandbox?.close() } catch (_: Throwable) {}
        v8Sandbox = null
    }

    private fun closeIdleRuntimes() {
        closeV8Runtime()
        try { quickJs?.close() } catch (_: Throwable) {}
        quickJs = null
        quickLibsLoaded = false
        quickLoadedHash = null
    }

    private fun isV8ProcessDeath(error: Throwable): Boolean {
        var cur: Throwable? = error
        var depth = 0
        while (cur != null && depth < 6) {
            if (cur is IsolateTerminatedException || cur is SandboxDeadException || cur is DeadObjectException) {
                return true
            }
            cur = cur.cause
            depth++
        }
        return false
    }

    private fun readAsset(name: String): String =
        app.assets.open("nsigsolver/$name").bufferedReader().use { it.readText() }

    private fun preprocessedFile(hash: String): File =
        File(app.cacheDir, "morphe_preprocessed_$hash.js")

    override suspend fun solve(
        playerJs: String,
        playerHash: String,
        nParams: List<String>,
        sParams: List<String>,
    ): MorpheJavaScript.SolveResult? = solveMutex.withLock {
        withContext(jsDispatcher) {
        val stdinJson = buildSolverRequest(nParams, sParams) ?: return@withContext null
        val supportsV8 = runCatching {
            CookieManager.getInstance()
            JavaScriptSandbox.isSupported()
        }.getOrDefault(false)

        val hasN = nParams.isNotEmpty()
        val hasSig = sParams.isNotEmpty()
        idleCloseJob?.cancel()
        activeSolves++
        return@withContext try {
            if (supportsV8 && v8UnsupportedPlayerHash != playerHash) {
                var v8RetriedAfterDeath = false
                while (true) {
                    try {
                        return@withContext solveWithV8(playerJs, playerHash, stdinJson, hasN, hasSig)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Throwable) {
                        // Android may kill the isolated JavaScriptSandbox process under memory pressure.
                        // Recreate it once and retry before falling back to QuickJS (Morphe #18062c95).
                        if (isV8ProcessDeath(error)) {
                            closeV8Runtime()
                            if (!v8RetriedAfterDeath) {
                                v8RetriedAfterDeath = true
                                TrackLog.w(TAG, "V8 JavaScriptSandbox terminated, recreating and retrying for $playerHash")
                                continue
                            }
                            TrackLog.w(TAG, "V8 JavaScriptSandbox terminated again for $playerHash, using QuickJS: ${error.message}")
                            break
                        }
                        v8UnsupportedPlayerHash = playerHash
                        TrackLog.w(TAG, "V8 JavaScriptSandbox solve failed for $playerHash, using QuickJS: ${error.message}")
                        break
                    }
                }
            }
            try {
                solveWithQuickJs(playerJs, playerHash, stdinJson, hasN, hasSig)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                TrackLog.w(TAG, "QuickJS solve failed: ${error.message}")
                null
            }
        } finally {
            activeSolves = (activeSolves - 1).coerceAtLeast(0)
            scheduleIdleClose()
        }
        }
    }

    private suspend fun solveWithV8(
        playerJs: String,
        playerHash: String,
        requestsJson: String,
        hasN: Boolean,
        hasSig: Boolean,
    ): MorpheJavaScript.SolveResult? {
        val sandbox = v8Sandbox ?: JavaScriptSandbox.createConnectedInstanceAsync(app).await().also {
            v8Sandbox = it
        }
        val isolate = v8Isolate ?: run {
            if (sandbox.isFeatureSupported(JavaScriptSandbox.JS_FEATURE_ISOLATE_MAX_HEAP_SIZE)) {
                val params = IsolateStartupParameters().apply { maxHeapSizeBytes = 128L * 1024 * 1024 }
                sandbox.createIsolate(params)
            } else {
                sandbox.createIsolate()
            }
        }.also { v8Isolate = it }

        if (!libsLoaded) {
            val initCode = buildString {
                append(readAsset("polyfill.js")).append('\n')
                append(readAsset("meriyah-6.1.4.min.js")).append('\n')
                append(readAsset("astring-1.9.0.min.js")).append('\n')
                append(readAsset("yt.solver.core.js")).append('\n')
                append(readAsset("yt.solver.wrapper.js")).append('\n')
            }
            isolate.evaluateJavaScriptAsync(initCode).await()
            libsLoaded = true
        }

        if (loadedPlayerHash != playerHash) {
            val preFile = preprocessedFile(playerHash)
            val preCode = preFile.takeIf { it.isFile }?.readText()
            if (!preCode.isNullOrBlank()) {
                isolate.evaluateJavaScriptAsync(
                    "setPreprocessedPlayer(${JsonPrimitive(preCode)}, ${JsonPrimitive(playerHash)}); true;",
                ).await()
            } else {
                isolate.evaluateJavaScriptAsync(
                    "setPlayer(${JsonPrimitive(playerJs)}, ${JsonPrimitive(playerHash)}); " +
                        "var _r = JSON.stringify(jscw({requests: [], output_preprocessed: true})); _r;",
                ).await()?.let { raw ->
                    savePreprocessedFromOutput(playerHash, raw)
                }
            }
            loadedPlayerHash = playerHash
        }

        val outRaw = isolate.evaluateJavaScriptAsync("JSON.stringify(jscw($requestsJson));").await()
            ?: return null
        return parseSolverOutput(outRaw, hasN = hasN, hasSig = hasSig)
    }

    private suspend fun solveWithQuickJs(
        playerJs: String,
        playerHash: String,
        requestsJson: String,
        hasN: Boolean,
        hasSig: Boolean,
    ): MorpheJavaScript.SolveResult? {
        val qjs = quickJs ?: QuickJs.create(jsDispatcher).apply {
            maxStackSize = 2L * 1024 * 1024
            memoryLimit = 128L * 1024 * 1024
            evaluationTimeoutMillis = 15_000L
        }.also { quickJs = it }
        if (!quickLibsLoaded) {
            val initCode = buildString {
                append(readAsset("polyfill.js")).append('\n')
                append(readAsset("meriyah-6.1.4.min.js")).append('\n')
                append(readAsset("astring-1.9.0.min.js")).append('\n')
                append(readAsset("yt.solver.core.js")).append('\n')
                append(readAsset("yt.solver.wrapper.js")).append('\n')
            }
            qjs.evaluate<Any?>(initCode)
            quickLibsLoaded = true
        }
        if (quickLoadedHash != playerHash) {
            val preFile = preprocessedFile(playerHash)
            val preCode = preFile.takeIf { it.isFile }?.readText()
            if (!preCode.isNullOrBlank()) {
                qjs.evaluate<Any?>("setPreprocessedPlayer(${JsonPrimitive(preCode)}, ${JsonPrimitive(playerHash)});")
            } else {
                qjs.evaluate<String?>(
                    "setPlayer(${JsonPrimitive(playerJs)}, ${JsonPrimitive(playerHash)}); " +
                        "JSON.stringify(jscw({requests: [], output_preprocessed: true}));",
                )?.let { raw -> savePreprocessedFromOutput(playerHash, raw) }
            }
            quickLoadedHash = playerHash
        }
        val outRaw = qjs.evaluate<String?>("JSON.stringify(jscw($requestsJson));") ?: return null
        return parseSolverOutput(outRaw, hasN = hasN, hasSig = hasSig)
    }

    private fun savePreprocessedFromOutput(playerHash: String, rawJson: String) {
        val root = runCatching { json.parseToJsonElement(rawJson) as? JsonObject }.getOrNull() ?: return
        val pre = (root["preprocessed_player"] as? JsonPrimitive)?.contentOrNull ?: return
        try {
            val out = preprocessedFile(playerHash)
            val tmp = File(app.cacheDir, "${out.name}.tmp")
            tmp.writeText(pre)
            tmp.renameTo(out)
            app.cacheDir.listFiles { f ->
                f.name.startsWith("morphe_preprocessed_") && f.name != out.name
            }?.forEach { it.delete() }
        } catch (_: Throwable) {}
    }

    private fun buildSolverRequest(nParams: List<String>, sParams: List<String>): String? {
        if (nParams.isEmpty() && sParams.isEmpty()) return null
        val obj = buildJsonObject {
            put(
                "requests",
                buildJsonArray {
                    if (nParams.isNotEmpty()) {
                        add(
                            buildJsonObject {
                                put("type", "n")
                                put("challenges", buildJsonArray { nParams.forEach { add(JsonPrimitive(it)) } })
                            },
                        )
                    }
                    if (sParams.isNotEmpty()) {
                        add(
                            buildJsonObject {
                                put("type", "sig")
                                put("challenges", buildJsonArray { sParams.forEach { add(JsonPrimitive(it)) } })
                            },
                        )
                    }
                },
            )
            put("output_preprocessed", false)
        }
        return obj.toString()
    }

    private fun parseSolverOutput(
        rawJson: String,
        hasN: Boolean,
        hasSig: Boolean,
    ): MorpheJavaScript.SolveResult? {
        val root = runCatching { json.parseToJsonElement(rawJson) as? JsonObject }.getOrNull() ?: return null
        if ((root["type"] as? JsonPrimitive)?.contentOrNull == "error") {
            TrackLog.w(TAG, "Solver error: ${(root["error"] as? JsonPrimitive)?.contentOrNull}")
            return null
        }
        val responses = root["responses"] as? JsonArray ?: return null
        val nOut = HashMap<String, String>()
        val sOut = HashMap<String, String>()
        val expectedOrder = buildList {
            if (hasN) add("n")
            if (hasSig) add("sig")
        }
        responses.forEachIndexed { idx, entry ->
            val obj = entry as? JsonObject ?: return@forEachIndexed
            if ((obj["type"] as? JsonPrimitive)?.contentOrNull == "error") {
                TrackLog.w(TAG, "Challenge solve item error: ${(obj["error"] as? JsonPrimitive)?.contentOrNull}")
                return@forEachIndexed
            }
            val data = obj["data"] as? JsonObject ?: return@forEachIndexed
            val targetMap = when (expectedOrder.getOrNull(idx)) {
                "n" -> nOut
                "sig" -> sOut
                else -> return@forEachIndexed
            }
            for ((k, v) in data) {
                val solved = (v as? JsonPrimitive)?.contentOrNull ?: continue
                targetMap[k] = solved
            }
        }
        return MorpheJavaScript.SolveResult(nOut, sOut)
    }

    companion object {
        private const val TAG = "MorpheJS"
        private const val IDLE_CLOSE_MS = 120_000L
    }
}

package com.motionsalt.core

import org.json.JSONObject

data class Dependency(val name: String, val state: String, val version: String?, val error: String?) {
    companion object {
        fun parseAll(deps: JSONObject?): List<Dependency> {
            val packages = deps?.o("packages") ?: return emptyList()
            return packages.keys().asSequence().toList().sorted().mapNotNull { name ->
                packages.o(name)?.let { Dependency(name, it.s("state") ?: "not_run", it.s("version"), it.s("error")) }
            }
        }
    }
}

enum class RuntimeState { Disconnected, NotRun, Installing, Failed, Ready, NeedsVerification }

enum class Recovery(val label: String) {
    Reconnect("Reconnect"), RunSetup("Run Setup"), RetrySetup("Retry Setup"), Verify("Verify runtime")
}

data class RuntimeView(val state: RuntimeState, val title: String, val detail: String, val recovery: Recovery?)

object RuntimeReadiness {
    fun evaluate(connected: Boolean, setup: SetupStatus?): RuntimeView {
        if (!connected) return RuntimeView(RuntimeState.Disconnected, "Runtime disconnected",
            "The Colab runtime is not answering. Reconnect, or run the notebook cell again and pair again.", Recovery.Reconnect)
        val failedDependency = setup?.dependencies?.firstOrNull { it.state == "failed" }
        return when {
            setup == null -> notRun()
            setup.state == "running" || setup.dependencyState == "installing" -> RuntimeView(RuntimeState.Installing,
                "Setting up", setup.running?.title ?: "Installing and checking packages", null)
            setup.state == "failed" || failedDependency != null -> RuntimeView(RuntimeState.Failed, "Setup failed",
                failedDependency?.error ?: setup.failed?.errorMessage ?: "A setup step failed.", Recovery.RetrySetup)
            setup.state == "done" && (setup.ready || setup.dependencyState == null) -> RuntimeView(RuntimeState.Ready,
                "Ready", "Packages imported and both engines initialized.", null)
            setup.dependencyState == "needs_verification" -> RuntimeView(RuntimeState.NeedsVerification,
                "Restarted, needs verification", "The backend restarted. Verify before starting work.", Recovery.Verify)
            setup.state == "done" -> RuntimeView(RuntimeState.Failed, "Not ready",
                "Setup finished but a required package is missing.", Recovery.RetrySetup)
            else -> notRun()
        }
    }

    private fun notRun() = RuntimeView(RuntimeState.NotRun, "Setup not run",
        "Run Setup to check this runtime and install what is missing.", Recovery.RunSetup)
}

/** The backend's /setup/diagnostics answer as label and value rows. */
object RuntimeDiagnostics {
    fun rows(r: JSONObject, connected: Boolean): List<Pair<String, String>> {
        val python = r.o("python")
        val lib = r.o("libtorrent")
        val cuda = r.o("cuda")
        val ff = r.o("ffmpeg")
        val gpus = r.a("gpus")
        val encoders = ff?.optJSONArray("nvenc_listed")?.let { a -> (0 until a.length()).joinToString { a.optString(it) } }
        return buildList {
            add("Connection" to if (connected) "Connected" else "Disconnected")
            add("Python" to "${python?.s("version") ?: "unknown"} at ${python?.s("path") ?: "unknown"}")
            add("libtorrent" to if (lib?.optBoolean("import_ok") == true) "${lib.s("version")} (import OK)"
                else "import failed: ${lib?.s("error") ?: "unknown"}")
            add("GPU" to if (gpus.isEmpty()) "None (CPU)" else gpus.joinToString {
                "${it.s("name")}, ${it.i("mem_free_mb") ?: "?"} of ${it.i("mem_total_mb") ?: "?"} MB VRAM free"
            })
            add("CUDA" to (cuda?.i("ctranslate2_devices")?.let { "$it device(s)" } ?: cuda?.s("ctranslate2_error") ?: "not checked"))
            add("PyTorch" to (cuda?.s("torch") ?: "unknown"))
            add("FFmpeg" to (ff?.s("version") ?: "missing"))
            add("GPU encoders listed" to (encoders?.takeIf { it.isNotEmpty() } ?: "none"))
            add("NVENC test encode" to if (r.optBoolean("nvenc_usable")) "passed" else "not usable: ${r.s("nvenc_reason") ?: "unknown"}")
            add("Dependencies" to (r.o("dependencies")?.s("state") ?: "unknown"))
            add("Ready" to if (r.optBoolean("ready")) "yes" else "no")
            r.s("hint")?.let { add("Note" to it) }
        }
    }
}

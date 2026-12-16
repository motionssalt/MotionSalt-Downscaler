package com.motionsalt.core

import org.json.JSONObject

data class SelfCheck(val id: String, val title: String, val state: String, val message: String?, val tookS: Double?) {
    /** StepperRow vocabulary. */
    val stepState get() = when (state) { "pass" -> "done"; "fail" -> "failed"; "skip" -> "skipped"; "running" -> "running"; else -> "pending" }
}
data class SelfTestStatus(val state: String, val checks: List<SelfCheck>, val summary: String?) {
    val finished get() = state == "done" || state == "failed"
    val failedCount get() = checks.count { it.state == "fail" }
    companion object {
        fun parse(r: JSONObject) = SelfTestStatus(
            r.s("state") ?: "idle",
            r.a("checks").map { SelfCheck(it.s("id").orEmpty(), it.s("title").orEmpty(), it.s("state") ?: "pending", it.s("message"), it.d("took_s")) },
            r.s("summary"),
        )
    }
}

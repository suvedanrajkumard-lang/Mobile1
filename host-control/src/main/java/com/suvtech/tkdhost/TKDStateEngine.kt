package com.suvtech.tkdhost

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

class TKDStateEngine(val dataDir: File) {

    val dataFile = File(dataDir, "suv_tkd_data.json")
    val musicDir = File(dataDir, "music").apply { mkdirs() }
    val customLogoFile = File(dataDir, "custom_logo.png")

    private val lock = Any()
    private val listeners = CopyOnWriteArrayList<(String) -> Unit>()

    private data class PendingVote(val judge: String, val side: String, val points: Int, val ts: Double)
    private val pendingVotes = mutableListOf<PendingVote>()
    private val undoStack = mutableListOf<JSONObject>()
    private val deviceToJudge = mutableMapOf<String, String>()

    @Volatile
    var lastPhoneHit: JSONObject = JSONObject().apply {
        put("ip", JSONObject.NULL)
        put("path", JSONObject.NULL)
        put("ts", JSONObject.NULL)
        put("count", 0)
    }

    private val state: JSONObject = defaultState()
    private val saveDirty = AtomicBoolean(false)
    @Volatile
    private var running = true

    companion object {
        val WIN_METHODS = linkedMapOf(
            "PTF" to "Win by Final Score",
            "PTG" to "Win by Point Gap",
            "PUN" to "Win by Punitive Declaration (Gam-jeom)",
            "SUP" to "Win by Superiority",
            "RSC" to "Referee Stops Contest",
            "KO" to "Win by Knockout",
            "WDR" to "Win by Withdrawal",
            "DSQ" to "Win by Disqualification",
            "DQB" to "Disqualification (Unsportsmanlike Behavior)",
            "BYE" to "Win by Bye",
            "GDP" to "Win by Golden Point"
        )

        val WT_POOMSAE_LIST = listOf(
            "Punches", "Basic 1", "Basic 2",
            "Taegeuk 1 Jang", "Taegeuk 2 Jang", "Taegeuk 3 Jang", "Taegeuk 4 Jang",
            "Taegeuk 5 Jang", "Taegeuk 6 Jang", "Taegeuk 7 Jang", "Taegeuk 8 Jang",
            "Koryo", "Keumgang", "Taebaek", "Pyongwon", "Sipjin", "Jitae",
            "Chonkwon", "Hansu", "Ilyeo"
        )

        val COURT_PRESETS = (1..12).map { "COURT $it" }

        val AGE_CATEGORIES = listOf(
            "Pee-Wee (Under 8)", "Sub-Junior (8-11)", "Cadet (12-14)", "Junior (15-17)",
            "Under 30 (18-30)", "Senior (18+)", "Under 40 (31-40)", "Under 50 (41-50)",
            "Under 60 (51-60)", "Under 65 (61-65)", "Over 65 (65+)", "Open / Custom"
        )

        data class BreakPreset(val title: String, val subtitle: String, val duration: Int)
        val BREAK_PRESETS = linkedMapOf(
            "match1" to BreakPreset("MATCH IN 1 MINUTE", "Get ready on deck", 60),
            "match2" to BreakPreset("MATCH IN 2 MINUTES", "Athletes report to mat", 120),
            "match5" to BreakPreset("MATCH IN 5 MINUTES", "Please report to the court", 300),
            "match10" to BreakPreset("MATCH IN 10 MINUTES", "Next bout warming up", 600),
            "lunch30" to BreakPreset("LUNCH BREAK", "Tournament resumes shortly", 1800),
            "lunch60" to BreakPreset("LUNCH BREAK", "Afternoon session coming up", 3600),
            "tea15" to BreakPreset("TEA BREAK", "Short refreshment break", 900),
            "warmup" to BreakPreset("WARM-UP TIME", "Prepare for next division", 300),
            "opening" to BreakPreset("OPENING CEREMONY", "Welcome to SUV Tech Solutions", 600),
            "medal" to BreakPreset("MEDAL CEREMONY", "Award presentation on podium", 900),
            "tech" to BreakPreset("TECHNICAL BREAK", "Mat inspection / pause", 300)
        )

        data class KyorugiPreset(
            val label: String, val ruleSystem: String, val roundsTotal: Int, val roundDuration: Int,
            val restDuration: Int, val ptgLimit: Int, val gamjeomLimit: Int, val advBodyPoints: Int, val advHeadPoints: Int
        )
        val KYORUGI_PRESETS = linkedMapOf(
            "senior_wt2026" to KyorugiPreset("Senior WT 2026 (2:00 • 6pt Spin)", "bestof3", 3, 120, 60, 12, 5, 4, 6),
            "senior_5pt" to KyorugiPreset("Senior Classic (2:00 • 5pt Spin)", "bestof3", 3, 120, 60, 12, 5, 4, 5),
            "junior" to KyorugiPreset("Junior (1:30 • Best-of-3)", "bestof3", 3, 90, 45, 12, 5, 4, 6),
            "cadet" to KyorugiPreset("Cadet (1:30 • Best-of-3)", "bestof3", 3, 90, 45, 12, 5, 4, 6),
            "subjunior" to KyorugiPreset("Sub-Junior (1:00 • Best-of-3)", "bestof3", 3, 60, 30, 12, 5, 4, 6),
            "peewee" to KyorugiPreset("Pee-Wee (1:00 • 2/3 Rounds)", "bestof3", 3, 60, 30, 12, 5, 4, 6)
        )

        val GAMJEOM_REASONS = listOf(
            "General Penalty", "Crossing Boundary Line", "Falling Down", "Avoiding / Passivity",
            "Grabbing / Holding / Pushing", "Lifting Leg >3s / Blocking", "Kick Below Waist",
            "Attack After Kal-yeo", "Attack Fallen Opponent", "Hitting Head With Hand", "Coach / Athlete Misconduct"
        )

        fun judgeLabel(jid: String): String =
            if (jid.startsWith("J") && jid.substring(1).toIntOrNull() != null) "Judge ${jid.substring(1)}" else jid

        private fun emptyHits() = JSONObject().apply {
            put("p1", 0); put("p2", 0); put("p3", 0); put("p4", 0); put("p6", 0)
        }

        private fun roundN(v: Double, decimals: Int): Double {
            val factor = when (decimals) {
                1 -> 10.0
                2 -> 100.0
                3 -> 1000.0
                else -> 100.0
            }
            return round(v * factor) / factor
        }

        private fun defaultState(): JSONObject = JSONObject().apply {
            put("brand", JSONObject().apply {
                put("appName", "SUV Tech Solutions")
                put("tournament", "SUV TECH SOLUTIONS — WT TAEKWONDO CHAMPIONSHIP")
                put("mat", "COURT 1")
                put("logoVersion", 1)
            })
            put("mode", "kyorugi")
            put("audio", JSONObject().apply {
                put("volume", 1.8)
                put("buzzerStyle", "arena")
                put("muted", false)
                put("lastEvent", JSONObject.NULL)
                put("eventSeq", 0)
            })
            put("judgesOnline", JSONObject())
            put("judgeSlots", JSONObject())
            put("showQrOnTv", false)
            put("tvStandby", false)
            put("poomsaeTvView", "score")
            put("schedule", JSONObject().apply {
                put("active", false)
                put("paused", false)
                put("title", "MATCH IN 5 MINUTES")
                put("subtitle", "Please report to Court 1")
                put("duration", 300)
                put("timeLeft", 300)
                put("preset", "match5")
                put("showQr", false)
            })
            put("kyorugi", JSONObject().apply {
                put("settings", JSONObject().apply {
                    put("ruleSystem", "bestof3")
                    put("roundsTotal", 3)
                    put("roundDuration", 120)
                    put("restDuration", 60)
                    put("preCountdown", 3)
                    put("ptgLimit", 12)
                    put("gamjeomLimit", 5)
                    put("ivrQuota", 1)
                    put("pt1Value", 1)
                    put("pt2Value", 2)
                    put("pt3Value", 3)
                    put("advBodyPoints", 4)
                    put("advHeadPoints", 6)
                    put("judgeCount", 3)
                    put("consensusCount", 1)
                    put("consensusWindowMs", 1200)
                    put("autoDeclareWinner", true)
                    put("kyeshiDuration", 60)
                    put("goldenPointDuration", 60)
                    put("goldenPointWinPts", 2)
                    put("lockWhenPaused", false)
                })
                put("match", JSONObject().apply {
                    put("matchNumber", 101)
                    put("ageCategory", "Senior (18+)")
                    put("weightCategory", "Male -68kg")
                    put("category", "Senior (18+) Male -68kg")
                    put("stage", "FINAL")
                    put("blueName", "ATHLETE BLUE")
                    put("blueClub", "SUV ACADEMY")
                    put("blueCoach", "COACH BLUE")
                    put("redName", "ATHLETE RED")
                    put("redClub", "TKD CLUB")
                    put("redCoach", "COACH RED")
                    put("flipped", false)
                })
                put("live", JSONObject().apply {
                    put("round", 1)
                    put("phase", "idle")
                    put("preCountLeft", 0)
                    put("timeLeft", 120)
                    put("restLeft", 60)
                    put("kyeshiLeft", 60)
                    put("knockdownActive", false)
                    put("knockdownCount", 0)
                    put("blueScore", 0)
                    put("redScore", 0)
                    put("blueGamjeom", 0)
                    put("redGamjeom", 0)
                    put("blueRoundsWon", 0)
                    put("redRoundsWon", 0)
                    put("blueTechPoints", 0)
                    put("redTechPoints", 0)
                    put("blueHits", emptyHits())
                    put("redHits", emptyHits())
                    put("roundBlueHits", emptyHits())
                    put("roundRedHits", emptyHits())
                    put("testMode", false)
                    put("doctorCall", false)
                    put("passivitySide", JSONObject.NULL)
                    put("blueIvr", 1)
                    put("redIvr", 1)
                    put("ivrRequest", JSONObject.NULL)
                    put("roundResults", JSONArray())
                    put("winner", JSONObject.NULL)
                    put("hitLog", JSONArray())
                    put("recentVotes", JSONArray())
                    put("canUndo", false)
                })
                put("queue", JSONArray())
                put("history", JSONArray())
            })
            put("recognized", JSONObject().apply {
                put("settings", JSONObject().apply {
                    put("roundsTotal", 2)
                    put("roundDuration", 90)
                    put("restDuration", 30)
                    put("preCountdown", 3)
                    put("judgeCount", 5)
                    put("matchFormat", "single")
                    put("dropHighLow", true)
                    put("maxAccuracy", 4.0)
                    put("maxPresentation", 6.0)
                    put("penaltyStep", 0.3)
                    put("autoBuzzer", true)
                })
                put("current", JSONObject().apply {
                    put("resetSeq", 1)
                    put("round", 1)
                    put("phase", "idle")
                    put("preCountLeft", 0)
                    put("timeLeft", 90)
                    put("restLeft", 30)
                    put("athleteName", "ATHLETE 1")
                    put("club", "SUV ACADEMY")
                    put("ageCategory", "Senior (18+)")
                    put("weightCategory", "Individual")
                    put("category", "Senior (18+) Individual")
                    put("poomsae1", "Taegeuk 7 Jang")
                    put("poomsae2", "Koryo")
                    put("poomsae3", "Keumgang")
                    put("poomsae", "Taegeuk 7 Jang")
                    put("side", "blue")
                    put("deductions", 0.0)
                    put("judges", JSONObject())
                    put("finalAccuracy", 4.0)
                    put("finalPresentation", 4.5)
                    put("finalTotal", 8.5)
                    put("droppedAcc", JSONArray())
                    put("droppedPres", JSONArray())
                    put("rawTotal", 8.5)
                    put("round1Result", JSONObject.NULL)
                    put("round2Result", JSONObject.NULL)
                    put("round3Result", JSONObject.NULL)
                    put("combinedAvg", JSONObject.NULL)
                    put("combinedPresAvg", JSONObject.NULL)
                    put("combinedRawAvg", JSONObject.NULL)
                    put("revealed", false)
                })
                put("h2h", JSONObject().apply {
                    put("blueName", "CHUNG ATHLETE"); put("blueClub", "TEAM BLUE")
                    put("blueScore1", JSONObject.NULL); put("blueScore2", JSONObject.NULL); put("blueScore3", JSONObject.NULL)
                    put("bluePresAvg", 0.0); put("blueAvg", JSONObject.NULL)
                    put("redName", "HONG ATHLETE"); put("redClub", "TEAM RED")
                    put("redScore1", JSONObject.NULL); put("redScore2", JSONObject.NULL); put("redScore3", JSONObject.NULL)
                    put("redPresAvg", 0.0); put("redAvg", JSONObject.NULL)
                })
                put("winner", JSONObject.NULL)
                put("queue", JSONArray())
                put("previousStack", JSONArray())
                put("rankings", JSONArray())
            })
            put("freestyle", JSONObject().apply {
                put("settings", JSONObject().apply {
                    put("judgeCount", 5)
                    put("timerDirection", "up")
                    put("timeMin", 90)
                    put("timeMax", 100)
                    put("preCountdown", 0)
                    put("dropHighLow", true)
                    put("penaltyStep", 0.3)
                    put("maxTechnical", 6.0)
                    put("maxPresentation", 4.0)
                })
                put("current", JSONObject().apply {
                    put("resetSeq", 1)
                    put("phase", "idle")
                    put("preCountLeft", 0)
                    put("athleteName", "FREESTYLE ATHLETE 1")
                    put("club", "SUV ACADEMY")
                    put("ageCategory", "Senior (18+)")
                    put("weightCategory", "Individual")
                    put("category", "Freestyle Individual Over 17")
                    put("musicFile", "")
                    put("timer", 0)
                    put("timerRunning", false)
                    put("deductions", 0.0)
                    put("deductionLog", JSONArray())
                    put("judges", JSONObject())
                    put("finalTech", 4.2)
                    put("finalPres", 2.8)
                    put("finalTotal", 7.0)
                    put("droppedTech", JSONArray())
                    put("droppedPres", JSONArray())
                    put("revealed", false)
                })
                put("winner", JSONObject.NULL)
                put("queue", JSONArray())
                put("previousStack", JSONArray())
                put("rankings", JSONArray())
            })
        }
    }

    init {
        loadFromDisk()
        synchronized(lock) {
            initPoomsaeJudges("recognized")
            initPoomsaeJudges("freestyle")
        }
        Thread({ timerLoop() }, "SUV-TimerLoop").apply { isDaemon = true; start() }
        Thread({ saverLoop() }, "SUV-SaverLoop").apply { isDaemon = true; start() }
    }

    fun shutdown() {
        running = false
    }

    fun addBroadcastListener(cb: (String) -> Unit) {
        listeners.add(cb)
    }

    fun removeBroadcastListener(cb: (String) -> Unit) {
        listeners.remove(cb)
    }

    fun getFullStateJson(): String = synchronized(lock) { state.toString() }

    fun getLightStateJson(): String = synchronized(lock) { buildLightState().toString() }

    fun getBrandMat(): String = synchronized(lock) { state.getJSONObject("brand").optString("mat", "COURT 1") }
    fun getBrandName(): String = synchronized(lock) { state.getJSONObject("brand").optString("appName", "SUV Tech Solutions") }
    fun getMode(): String = synchronized(lock) { state.optString("mode", "kyorugi") }

    fun recordPhoneHit(ip: String?, path: String) {
        if (ip.isNullOrBlank() || ip.startsWith("127.") || ip == "::1") return
        synchronized(lock) {
            val cnt = lastPhoneHit.optInt("count", 0) + 1
            lastPhoneHit = JSONObject().apply {
                put("ip", ip)
                put("path", path)
                put("ts", timeStr())
                put("count", cnt)
            }
        }
    }

    fun bumpLogoVersion() {
        synchronized(lock) {
            val b = state.getJSONObject("brand")
            b.put("logoVersion", b.optInt("logoVersion", 1) + 1)
            broadcastLocked()
        }
    }

    fun getHistoryById(id: String): JSONObject? {
        synchronized(lock) {
            val hist = state.getJSONObject("kyorugi").getJSONArray("history")
            for (i in 0 until hist.length()) {
                val h = hist.getJSONObject(i)
                if (h.optString("id") == id) return JSONObject(h.toString())
            }
            return null
        }
    }

    fun getInfoJson(port: Int): JSONObject = synchronized(lock) {
        val lan = NetUtils.getLanIp()
        JSONObject().apply {
            put("app", "SUV Tech Solutions")
            put("lanIp", lan)
            put("allIps", NetUtils.getAllLanIpsJson())
            put("port", port)
            put("qrUrl", "http://$lan:$port/referee?auto=1")
            put("winMethods", JSONObject().apply { WIN_METHODS.forEach { (k, v) -> put(k, v) } })
            put("poomsaeList", JSONArray(WT_POOMSAE_LIST))
            put("ageCategories", JSONArray(AGE_CATEGORIES))
            put("courtList", JSONArray(COURT_PRESETS))
            put("breakPresets", JSONObject().apply {
                BREAK_PRESETS.forEach { (k, v) ->
                    put(k, JSONObject().apply { put("title", v.title); put("subtitle", v.subtitle); put("duration", v.duration) })
                }
            })
            put("kyorugiPresets", JSONObject().apply {
                KYORUGI_PRESETS.forEach { (k, v) ->
                    put(k, JSONObject().apply {
                        put("label", v.label); put("ruleSystem", v.ruleSystem); put("roundsTotal", v.roundsTotal)
                        put("roundDuration", v.roundDuration); put("restDuration", v.restDuration)
                        put("ptgLimit", v.ptgLimit); put("gamjeomLimit", v.gamjeomLimit)
                        put("advBodyPoints", v.advBodyPoints); put("advHeadPoints", v.advHeadPoints)
                    })
                }
            })
            put("gamjeomReasons", JSONArray(GAMJEOM_REASONS))
            put("lastPhoneHit", JSONObject(lastPhoneHit.toString()))
        }
    }

    private fun mergeObj(dst: JSONObject, src: JSONObject?) {
        if (src == null) return
        val keys = src.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            dst.put(k, src.get(k))
        }
    }

    private fun loadFromDisk() {
        if (!dataFile.exists()) return
        try {
            val saved = JSONObject(dataFile.readText(Charsets.UTF_8))
            synchronized(lock) {
                mergeObj(state.getJSONObject("brand"), saved.optJSONObject("brand"))
                mergeObj(state.getJSONObject("audio"), saved.optJSONObject("audio"))
                saved.optJSONObject("kyorugi")?.let { sk ->
                    val dk = state.getJSONObject("kyorugi")
                    mergeObj(dk.getJSONObject("settings"), sk.optJSONObject("settings"))
                    mergeObj(dk.getJSONObject("match"), sk.optJSONObject("match"))
                    sk.optJSONArray("queue")?.let { dk.put("queue", it) }
                    sk.optJSONArray("history")?.let { dk.put("history", it) }
                    val ks = dk.getJSONObject("settings")
                    val kl = dk.getJSONObject("live")
                    kl.put("timeLeft", ks.optInt("roundDuration", 120))
                    kl.put("restLeft", ks.optInt("restDuration", 60))
                    kl.put("kyeshiLeft", ks.optInt("kyeshiDuration", 60))
                    kl.put("blueIvr", ks.optInt("ivrQuota", 1))
                    kl.put("redIvr", ks.optInt("ivrQuota", 1))
                }
                for (m in listOf("recognized", "freestyle")) {
                    saved.optJSONObject(m)?.let { sm ->
                        val dm = state.getJSONObject(m)
                        mergeObj(dm.getJSONObject("settings"), sm.optJSONObject("settings"))
                        sm.optJSONArray("rankings")?.let { dm.put("rankings", it) }
                        sm.optJSONArray("queue")?.let { dm.put("queue", it) }
                        sm.optJSONArray("previousStack")?.let { dm.put("previousStack", it) }
                    }
                }
                val rs = state.getJSONObject("recognized").getJSONObject("settings")
                val rc = state.getJSONObject("recognized").getJSONObject("current")
                rc.put("timeLeft", rs.optInt("roundDuration", 90))
                rc.put("restLeft", rs.optInt("restDuration", 30))
            }
        } catch (_: Exception) {}
    }

    private fun scheduleSave() {
        saveDirty.set(true)
    }

    private fun saverLoop() {
        while (running) {
            try { Thread.sleep(1200L) } catch (_: InterruptedException) { break }
            if (!saveDirty.getAndSet(false)) continue
            try {
                val payload = synchronized(lock) {
                    JSONObject().apply {
                        put("brand", JSONObject(state.getJSONObject("brand").toString()))
                        put("audio", JSONObject().apply {
                            val a = state.getJSONObject("audio")
                            put("volume", a.optDouble("volume", 1.8))
                            put("buzzerStyle", a.optString("buzzerStyle", "arena"))
                            put("muted", a.optBoolean("muted", false))
                        })
                        put("kyorugi", JSONObject().apply {
                            val k = state.getJSONObject("kyorugi")
                            put("settings", JSONObject(k.getJSONObject("settings").toString()))
                            put("match", JSONObject(k.getJSONObject("match").toString()))
                            put("queue", sliceArray(k.getJSONArray("queue"), 200))
                            put("history", sliceArray(k.getJSONArray("history"), 200))
                        })
                        for (m in listOf("recognized", "freestyle")) {
                            put(m, JSONObject().apply {
                                val pm = state.getJSONObject(m)
                                put("settings", JSONObject(pm.getJSONObject("settings").toString()))
                                put("queue", sliceArray(pm.getJSONArray("queue"), 200))
                                put("previousStack", sliceArrayTail(pm.getJSONArray("previousStack"), 60))
                                put("rankings", sliceArray(pm.getJSONArray("rankings"), 200))
                            })
                        }
                    }.toString(2)
                }
                val tmp = File(dataDir, "suv_tkd_data.json.tmp")
                tmp.writeText(payload, Charsets.UTF_8)
                tmp.renameTo(dataFile)
            } catch (_: Exception) {}
        }
    }

    private fun sliceArray(arr: JSONArray, maxLen: Int): JSONArray {
        val out = JSONArray()
        for (i in 0 until min(arr.length(), maxLen)) out.put(arr.get(i))
        return out
    }

    private fun sliceArrayTail(arr: JSONArray, maxLen: Int): JSONArray {
        val out = JSONArray()
        val start = max(0, arr.length() - maxLen)
        for (i in start until arr.length()) out.put(arr.get(i))
        return out
    }

    private fun nowSec(): Double = System.currentTimeMillis() / 1000.0
    private fun timeStr(): String = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
    private fun dateTimeStr(): String = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
    private fun fmtClock(secs: Int): String {
        val s = max(0, secs)
        return String.format(Locale.US, "%02d:%02d", s / 60, s % 60)
    }

    private fun emitSound(name: String) {
        val a = state.getJSONObject("audio")
        a.put("lastEvent", name)
        a.put("eventSeq", a.optInt("eventSeq", 0) + 1)
    }

    private fun pushUndo() {
        val snap = JSONObject(state.getJSONObject("kyorugi").getJSONObject("live").toString())
        snap.remove("recentVotes")
        snap.remove("canUndo")
        undoStack.add(snap)
        if (undoStack.size > 35) undoStack.removeAt(0)
        state.getJSONObject("kyorugi").getJSONObject("live").put("canUndo", true)
    }

    private fun buildLightState(): JSONObject {
        val copy = JSONObject(state.toString())
        val k = copy.getJSONObject("kyorugi")
        val hist = k.getJSONArray("history")
        val slim = JSONArray()
        for (i in 0 until min(hist.length(), 60)) {
            val h = JSONObject(hist.getJSONObject(i).toString())
            h.remove("hitLog")
            slim.put(h)
        }
        k.put("history", slim)
        return copy
    }

    private fun broadcastLocked() {
        val now = nowSec()
        val jo = state.getJSONObject("judgesOnline")
        val freshJo = JSONObject()
        val jKeys = jo.keys()
        while (jKeys.hasNext()) {
            val k = jKeys.next()
            val v = jo.optJSONObject(k) ?: continue
            if (now - v.optDouble("lastSeen", 0.0) < 15.0) freshJo.put(k, v)
        }
        state.put("judgesOnline", freshJo)

        val slots = state.getJSONObject("judgeSlots")
        val freshSlots = JSONObject()
        val sKeys = slots.keys()
        while (sKeys.hasNext()) {
            val jid = sKeys.next()
            val info = slots.optJSONObject(jid) ?: continue
            val age = now - info.optDouble("lastSeen", 0.0)
            if (age < 180.0) {
                info.put("online", age < 15.0)
                freshSlots.put(jid, info)
            } else {
                val dev = info.optString("deviceId", "")
                if (dev.isNotEmpty() && deviceToJudge[dev] == jid) deviceToJudge.remove(dev)
            }
        }
        state.put("judgeSlots", freshSlots)

        val kl = state.getJSONObject("kyorugi").getJSONObject("live")
        val rv = kl.getJSONArray("recentVotes")
        val freshRv = JSONArray()
        for (i in 0 until rv.length()) {
            val v = rv.getJSONObject(i)
            if (now - v.optDouble("ts", 0.0) < 1.4) freshRv.put(v)
        }
        kl.put("recentVotes", freshRv)
        kl.put("canUndo", undoStack.isNotEmpty())

        val payload = buildLightState().toString()
        for (cb in listeners) {
            try { cb(payload) } catch (_: Exception) {}
        }
    }

    private fun logHit(text: String, side: String = "neutral", kind: String = "info", pts: Int = 0) {
        val kl = state.getJSONObject("kyorugi").getJSONObject("live")
        val entry = JSONObject().apply {
            put("id", UUID.randomUUID().toString().take(8))
            put("ts", timeStr())
            put("round", kl.optInt("round", 1))
            put("time", fmtClock(kl.optInt("timeLeft", 0)))
            put("text", text)
            put("side", side)
            put("kind", kind)
            put("pts", pts)
        }
        val old = kl.getJSONArray("hitLog")
        val next = JSONArray()
        next.put(entry)
        for (i in 0 until min(old.length(), 149)) next.put(old.get(i))
        kl.put("hitLog", next)
    }

    private fun recordHitStat(side: String, pts: Int, delta: Int = 1) {
        val key = when {
            pts == 1 -> "p1"
            pts == 2 -> "p2"
            pts == 3 -> "p3"
            pts == 4 -> "p4"
            pts >= 5 -> "p6"
            else -> return
        }
        val kl = state.getJSONObject("kyorugi").getJSONObject("live")
        val hmap = kl.getJSONObject(if (side == "blue") "blueHits" else "redHits")
        val rmap = kl.getJSONObject(if (side == "blue") "roundBlueHits" else "roundRedHits")
        hmap.put(key, max(0, hmap.optInt(key, 0) + delta))
        rmap.put(key, max(0, rmap.optInt(key, 0) + delta))
    }

    private fun initPoomsaeJudges(mode: String) {
        val pm = state.getJSONObject(mode)
        val count = pm.getJSONObject("settings").optInt("judgeCount", 5)
        val judges = JSONObject()
        for (i in 1..count) {
            val jid = "J$i"
            if (mode == "recognized") {
                val maxA = pm.getJSONObject("settings").optDouble("maxAccuracy", 4.0)
                judges.put(jid, JSONObject().apply {
                    put("acc", maxA); put("sp", 1.5); put("rt", 1.5); put("ee", 1.5); put("submitted", false)
                })
            } else {
                judges.put(jid, JSONObject().apply {
                    for (t in 1..6) put("t$t", 0.7)
                    for (p in 1..4) put("p$p", 0.7)
                    put("submitted", false)
                })
            }
        }
        pm.getJSONObject("current").put("judges", judges)
        recalcPoomsae(mode)
    }

    private fun avgWithDrop(pairs: List<Pair<String, Double>>, drop: Boolean): Pair<Double, List<String>> {
        if (pairs.isEmpty()) return Pair(0.0, emptyList())
        val sorted = pairs.sortedBy { it.second }
        return if (drop && sorted.size >= 5) {
            val dropped = listOf(sorted.first().first, sorted.last().first)
            val used = sorted.subList(1, sorted.size - 1).map { it.second }
            Pair(roundN(used.average(), 3), dropped)
        } else {
            Pair(roundN(sorted.map { it.second }.average(), 3), emptyList())
        }
    }

    private fun recalcPoomsae(mode: String) {
        val pm = state.getJSONObject(mode)
        val cur = pm.getJSONObject("current")
        val sett = pm.getJSONObject("settings")
        val judges = cur.getJSONObject("judges")
        val drop = sett.optBoolean("dropHighLow", true) && sett.optInt("judgeCount", 5) >= 5
        val keys = mutableListOf<String>()
        val it = judges.keys()
        while (it.hasNext()) keys.add(it.next())
        keys.sort()

        if (mode == "recognized") {
            val maxA = sett.optDouble("maxAccuracy", 4.0)
            val maxP = sett.optDouble("maxPresentation", 6.0)
            val accList = mutableListOf<Pair<String, Double>>()
            val presList = mutableListOf<Pair<String, Double>>()
            for (jid in keys) {
                val j = judges.getJSONObject(jid)
                val acc = roundN(max(0.0, min(maxA, j.optDouble("acc", maxA))), 2)
                val pres = roundN(max(0.0, min(maxP, j.optDouble("sp", 1.5) + j.optDouble("rt", 1.5) + j.optDouble("ee", 1.5))), 2)
                accList.add(jid to acc)
                presList.add(jid to pres)
            }
            val (fAcc, dAcc) = avgWithDrop(accList, drop)
            val (fPres, dPres) = avgWithDrop(presList, drop)
            val ded = roundN(cur.optDouble("deductions", 0.0), 2)
            val rawTot = if (accList.isNotEmpty()) {
                roundN(max(0.0, accList.map { it.second }.average() + presList.map { it.second }.average() - ded), 3)
            } else 0.0

            cur.put("finalAccuracy", fAcc)
            cur.put("finalPresentation", fPres)
            cur.put("droppedAcc", JSONArray(dAcc))
            cur.put("droppedPres", JSONArray(dPres))
            cur.put("finalTotal", roundN(max(0.0, fAcc + fPres - ded), 3))
            cur.put("rawTotal", rawTot)

            val curR = cur.optInt("round", 1)
            val r1 = cur.optJSONObject("round1Result")
            val r2 = cur.optJSONObject("round2Result")
            val r3 = cur.optJSONObject("round3Result")
            if (curR >= 2) {
                val parts = mutableListOf<Triple<Double, Double, Double>>()
                if (r1 != null) parts.add(Triple(r1.optDouble("total"), r1.optDouble("pres"), r1.optDouble("rawTotal", r1.optDouble("total"))))
                if (curR == 2) {
                    if (r2 != null) parts.add(Triple(r2.optDouble("total"), r2.optDouble("pres"), r2.optDouble("rawTotal", r2.optDouble("total"))))
                    else parts.add(Triple(cur.optDouble("finalTotal"), fPres, rawTot))
                } else {
                    if (r2 != null) parts.add(Triple(r2.optDouble("total"), r2.optDouble("pres"), r2.optDouble("rawTotal", r2.optDouble("total"))))
                    if (r3 != null) parts.add(Triple(r3.optDouble("total"), r3.optDouble("pres"), r3.optDouble("rawTotal", r3.optDouble("total"))))
                    else parts.add(Triple(cur.optDouble("finalTotal"), fPres, rawTot))
                }
                if (parts.size >= 2) {
                    val n = parts.size.toDouble()
                    cur.put("combinedAvg", roundN(parts.sumOf { it.first } / n, 3))
                    cur.put("combinedPresAvg", roundN(parts.sumOf { it.second } / n, 3))
                    cur.put("combinedRawAvg", roundN(parts.sumOf { it.third } / n, 3))
                } else {
                    cur.put("combinedAvg", JSONObject.NULL)
                    cur.put("combinedPresAvg", JSONObject.NULL)
                    cur.put("combinedRawAvg", JSONObject.NULL)
                }
            } else {
                cur.put("combinedAvg", JSONObject.NULL)
                cur.put("combinedPresAvg", JSONObject.NULL)
                cur.put("combinedRawAvg", JSONObject.NULL)
            }
        } else {
            val techList = mutableListOf<Pair<String, Double>>()
            val presList = mutableListOf<Pair<String, Double>>()
            for (jid in keys) {
                val j = judges.getJSONObject(jid)
                val tech = roundN((1..6).sumOf { j.optDouble("t$it", 0.7) }, 2)
                val pres = roundN((1..4).sumOf { j.optDouble("p$it", 0.7) }, 2)
                techList.add(jid to tech)
                presList.add(jid to pres)
            }
            val (fTech, dTech) = avgWithDrop(techList, drop)
            val (fPres, dPres) = avgWithDrop(presList, drop)
            val ded = roundN(cur.optDouble("deductions", 0.0), 2)
            cur.put("finalTech", fTech)
            cur.put("finalPres", fPres)
            cur.put("droppedTech", JSONArray(dTech))
            cur.put("droppedPres", JSONArray(dPres))
            cur.put("finalTotal", roundN(max(0.0, fTech + fPres - ded), 3))
        }
    }

    private fun timerLoop() {
        while (running) {
            try { Thread.sleep(1000L) } catch (_: InterruptedException) { break }
            synchronized(lock) {
                var changed = false
                // KYORUGI
                val kl = state.getJSONObject("kyorugi").getJSONObject("live")
                when (kl.optString("phase")) {
                    "precountdown" -> {
                        val next = kl.optInt("preCountLeft", 0) - 1
                        kl.put("preCountLeft", next)
                        changed = true
                        if (next > 0) emitSound("beep") else {
                            kl.put("phase", "running")
                            emitSound("gong")
                            logHit("Round ${kl.optInt("round", 1)} STARTED (Shijak)")
                        }
                    }
                    "running" -> {
                        val t = kl.optInt("timeLeft", 0)
                        if (t > 0) {
                            val nt = t - 1
                            kl.put("timeLeft", nt)
                            changed = true
                            if (nt == 10) emitSound("warn10")
                            else if (nt == 0) handleKyorugiRoundEnd()
                        }
                    }
                    "rest" -> {
                        val r = kl.optInt("restLeft", 0)
                        if (r > 0) {
                            val nr = r - 1
                            kl.put("restLeft", nr)
                            changed = true
                            if (nr == 10) emitSound("warn10")
                            else if (nr == 0) {
                                kl.put("phase", "idle")
                                emitSound("gong")
                                logHit("Rest Over — Ready for Round ${kl.optInt("round", 1)}")
                            }
                        }
                    }
                    "kyeshi" -> {
                        val k = kl.optInt("kyeshiLeft", 0)
                        if (k > 0) {
                            val nk = k - 1
                            kl.put("kyeshiLeft", nk)
                            changed = true
                            if (nk == 10) emitSound("warn10")
                            else if (nk == 0) {
                                kl.put("phase", "paused")
                                kl.put("doctorCall", false)
                                emitSound("buzzer")
                                logHit("Kye-shi (Medical Timeout) ended")
                            }
                        }
                    }
                }
                if (kl.optBoolean("knockdownActive", false)) {
                    val kc = kl.optInt("knockdownCount", 0) + 1
                    kl.put("knockdownCount", kc)
                    changed = true
                    emitSound("beep")
                    if (kc >= 10) {
                        kl.put("knockdownActive", false)
                        emitSound("buzzer")
                        logHit("Knockdown 10-Count Reached (KO Ready)")
                    }
                }

                // RECOGNIZED POOMSAE
                val rc = state.getJSONObject("recognized").getJSONObject("current")
                val rs = state.getJSONObject("recognized").getJSONObject("settings")
                when (rc.optString("phase")) {
                    "precountdown" -> {
                        val n = rc.optInt("preCountLeft", 0) - 1
                        rc.put("preCountLeft", n)
                        changed = true
                        if (n > 0) emitSound("beep") else { rc.put("phase", "running"); emitSound("gong") }
                    }
                    "running" -> {
                        val t = rc.optInt("timeLeft", 0)
                        if (t > 0) {
                            val nt = t - 1
                            rc.put("timeLeft", nt)
                            changed = true
                            if (nt == 10) emitSound("warn10")
                            else if (nt == 0) {
                                rc.put("phase", "paused")
                                if (rs.optBoolean("autoBuzzer", true)) emitSound("buzzer")
                            }
                        }
                    }
                    "rest" -> {
                        val r = rc.optInt("restLeft", 0)
                        if (r > 0) {
                            val nr = r - 1
                            rc.put("restLeft", nr)
                            changed = true
                            if (nr == 5) emitSound("warn10")
                            else if (nr == 0) { rc.put("phase", "idle"); emitSound("gong") }
                        }
                    }
                }

                // FREESTYLE POOMSAE
                val fc = state.getJSONObject("freestyle").getJSONObject("current")
                val fs = state.getJSONObject("freestyle").getJSONObject("settings")
                if (fc.optString("phase") == "precountdown") {
                    val n = fc.optInt("preCountLeft", 0) - 1
                    fc.put("preCountLeft", n)
                    changed = true
                    if (n > 0) emitSound("beep") else { fc.put("phase", "running"); fc.put("timerRunning", true); emitSound("gong") }
                } else if (fc.optBoolean("timerRunning", false)) {
                    changed = true
                    if (fs.optString("timerDirection", "up") == "reverse") {
                        val t = fc.optInt("timer", 0)
                        if (t > 0) {
                            val nt = t - 1
                            fc.put("timer", nt)
                            if (nt == 10) emitSound("warn10")
                            else if (nt == 0) { fc.put("timerRunning", false); fc.put("phase", "paused"); emitSound("buzzer") }
                        }
                    } else {
                        val nt = fc.optInt("timer", 0) + 1
                        fc.put("timer", nt)
                        if (nt == fs.optInt("timeMin", 90) || nt == fs.optInt("timeMax", 100)) emitSound("beep")
                    }
                }

                // SCHEDULE / BREAK COUNTDOWN
                val sch = state.getJSONObject("schedule")
                if (sch.optBoolean("active", false) && !sch.optBoolean("paused", false)) {
                    val st = sch.optInt("timeLeft", 0)
                    if (st > 0) {
                        val nst = st - 1
                        sch.put("timeLeft", nst)
                        changed = true
                        if (nst == 60 || nst == 10) emitSound("warn10")
                        else if (nst == 0) { sch.put("paused", true); emitSound("buzzer") }
                    }
                }

                // Auto-clear expired judge LED flashes even while paused
                val now = nowSec()
                val rv = kl.getJSONArray("recentVotes")
                for (i in 0 until rv.length()) {
                    if (now - rv.getJSONObject(i).optDouble("ts", 0.0) >= 1.4) {
                        changed = true; break
                    }
                }

                if (changed) broadcastLocked()
            }
        }
    }

    private fun finishRoundBestOf3(winnerSide: String, method: String) {
        val k = state.getJSONObject("kyorugi")
        val kl = k.getJSONObject("live")
        val ks = k.getJSONObject("settings")
        val km = k.getJSONObject("match")
        kl.getJSONArray("roundResults").put(JSONObject().apply {
            put("round", kl.optInt("round", 1))
            put("blue", kl.optInt("blueScore", 0))
            put("red", kl.optInt("redScore", 0))
            put("blueGj", kl.optInt("blueGamjeom", 0))
            put("redGj", kl.optInt("redGamjeom", 0))
            put("winner", winnerSide)
            put("method", method)
        })
        if (winnerSide == "blue") kl.put("blueRoundsWon", kl.optInt("blueRoundsWon", 0) + 1)
        else if (winnerSide == "red") kl.put("redRoundsWon", kl.optInt("redRoundsWon", 0) + 1)

        emitSound("buzzer")
        val wname = if (winnerSide == "blue") km.optString("blueName") else km.optString("redName")
        logHit("Round ${kl.optInt("round", 1)} Winner: $wname ($method)", winnerSide)

        val roundsTotal = ks.optInt("roundsTotal", 3)
        val needed = (roundsTotal / 2) + 1
        val bWon = kl.optInt("blueRoundsWon", 0)
        val rWon = kl.optInt("redRoundsWon", 0)
        if (ks.optBoolean("autoDeclareWinner", true) && (bWon >= needed || rWon >= needed)) {
            declareKyorugiWinner(winnerSide, method)
        } else if (kl.optInt("round", 1) >= roundsTotal) {
            when {
                bWon > rWon -> declareKyorugiWinner("blue", "PTF")
                rWon > bWon -> declareKyorugiWinner("red", "PTF")
                else -> { kl.put("phase", "round_end"); logHit("Rounds tied — Select Superiority (SUP) or click OK END") }
            }
        } else {
            kl.put("round", kl.optInt("round", 1) + 1)
            kl.put("blueScore", 0); kl.put("redScore", 0)
            kl.put("blueGamjeom", 0); kl.put("redGamjeom", 0)
            kl.put("blueTechPoints", 0); kl.put("redTechPoints", 0)
            kl.put("roundBlueHits", emptyHits()); kl.put("roundRedHits", emptyHits())
            kl.put("timeLeft", ks.optInt("roundDuration", 120))
            kl.put("restLeft", ks.optInt("restDuration", 60))
            kl.put("phase", "rest")
        }
    }

    private fun handleKyorugiRoundEnd() {
        val k = state.getJSONObject("kyorugi")
        val kl = k.getJSONObject("live")
        val ks = k.getJSONObject("settings")
        val rTot = ks.optInt("roundsTotal", 3)
        val bs = kl.optInt("blueScore", 0)
        val rs = kl.optInt("redScore", 0)

        if (kl.optInt("round", 1) > rTot) {
            emitSound("buzzer")
            if (bs != rs) declareKyorugiWinner(if (bs > rs) "blue" else "red", "GDP")
            else { kl.put("phase", "round_end"); logHit("Golden Point Tied — Select Superiority (SUP)") }
            return
        }

        if (ks.optString("ruleSystem", "bestof3") == "bestof3") {
            when {
                bs > rs -> finishRoundBestOf3("blue", "PTF")
                rs > bs -> finishRoundBestOf3("red", "PTF")
                else -> {
                    val bh = kl.getJSONObject("roundBlueHits")
                    val rh = kl.getJSONObject("roundRedHits")
                    val bVec = intArrayOf(kl.optInt("blueTechPoints"), bh.optInt("p6"), bh.optInt("p4"), bh.optInt("p3"), bh.optInt("p2"), bh.optInt("p1"), -kl.optInt("blueGamjeom"))
                    val rVec = intArrayOf(kl.optInt("redTechPoints"), rh.optInt("p6"), rh.optInt("p4"), rh.optInt("p3"), rh.optInt("p2"), rh.optInt("p1"), -kl.optInt("redGamjeom"))
                    var cmp = 0
                    for (i in bVec.indices) {
                        if (bVec[i] != rVec[i]) { cmp = bVec[i].compareTo(rVec[i]); break }
                    }
                    when {
                        cmp > 0 -> finishRoundBestOf3("blue", "SUP")
                        cmp < 0 -> finishRoundBestOf3("red", "SUP")
                        else -> {
                            kl.put("phase", "round_end"); emitSound("buzzer")
                            logHit("Round ${kl.optInt("round", 1)} TIED ($bs-$rs) — Pick Round Winner (SUP)")
                        }
                    }
                }
            }
        } else {
            kl.getJSONArray("roundResults").put(JSONObject().apply {
                put("round", kl.optInt("round", 1))
                put("blue", bs); put("red", rs)
                put("blueGj", kl.optInt("blueGamjeom")); put("redGj", kl.optInt("redGamjeom"))
                put("winner", if (bs > rs) "blue" else if (rs > bs) "red" else "tie")
                put("method", "PTF")
            })
            emitSound("buzzer")
            if (kl.optInt("round", 1) < rTot) {
                kl.put("round", kl.optInt("round", 1) + 1)
                kl.put("timeLeft", ks.optInt("roundDuration", 120))
                kl.put("restLeft", ks.optInt("restDuration", 60))
                kl.put("phase", "rest")
            } else if (ks.optBoolean("autoDeclareWinner", true) && bs != rs) {
                declareKyorugiWinner(if (bs > rs) "blue" else "red", "PTF")
            } else {
                kl.put("phase", "round_end")
                logHit("Match Tied — Start Golden Point (GDP) or Declare SUP")
            }
        }
    }

    private fun checkKyorugiAutoRules() {
        val k = state.getJSONObject("kyorugi")
        val kl = k.getJSONObject("live")
        val ks = k.getJSONObject("settings")
        if (kl.optString("phase") == "finished" || !kl.isNull("winner")) return
        if (!ks.optBoolean("autoDeclareWinner", true)) return

        val rTot = ks.optInt("roundsTotal", 3)
        val bs = kl.optInt("blueScore", 0); val rs = kl.optInt("redScore", 0)
        val bgj = kl.optInt("blueGamjeom", 0); val rgj = kl.optInt("redGamjeom", 0)

        if (kl.optInt("round", 1) > rTot) {
            val gp = ks.optInt("goldenPointWinPts", 2)
            if (bs >= gp || rgj >= 2) { declareKyorugiWinner("blue", "GDP"); return }
            if (rs >= gp || bgj >= 2) { declareKyorugiWinner("red", "GDP"); return }
            return
        }

        val gjLim = ks.optInt("gamjeomLimit", 5)
        if (gjLim > 0) {
            if (bgj >= gjLim) {
                if (ks.optString("ruleSystem") == "bestof3") finishRoundBestOf3("red", "PUN") else declareKyorugiWinner("red", "PUN")
                return
            }
            if (rgj >= gjLim) {
                if (ks.optString("ruleSystem") == "bestof3") finishRoundBestOf3("blue", "PUN") else declareKyorugiWinner("blue", "PUN")
                return
            }
        }

        val ptgLim = ks.optInt("ptgLimit", 12)
        if (ptgLim > 0) {
            val diff = bs - rs
            if (abs(diff) >= ptgLim) {
                val side = if (diff > 0) "blue" else "red"
                if (ks.optString("ruleSystem") == "bestof3") finishRoundBestOf3(side, "PTG")
                else if (kl.optInt("round", 1) >= 2) declareKyorugiWinner(side, "PTG")
            }
        }
    }

    private fun declareKyorugiWinner(side: String, method: String) {
        val k = state.getJSONObject("kyorugi")
        val kl = k.getJSONObject("live")
        val km = k.getJSONObject("match")
        kl.put("phase", "finished")
        kl.put("knockdownActive", false)
        kl.put("doctorCall", false)
        val name = if (side == "blue") km.optString("blueName") else km.optString("redName")
        val club = if (side == "blue") km.optString("blueClub") else km.optString("redClub")
        val mName = WIN_METHODS[method] ?: method
        kl.put("winner", JSONObject().apply {
            put("side", side); put("name", name); put("club", club)
            put("method", method); put("methodName", mName)
            put("blueScore", kl.optInt("blueScore")); put("redScore", kl.optInt("redScore"))
            put("blueRoundsWon", kl.optInt("blueRoundsWon")); put("redRoundsWon", kl.optInt("redRoundsWon"))
            put("showOverlay", true)
        })
        emitSound("victory")
        logHit("OK END — WINNER: $name (${side.uppercase()}) [$method]", side)

        val histItem = JSONObject().apply {
            put("id", UUID.randomUUID().toString().take(8))
            put("timestamp", dateTimeStr())
            put("matchNumber", km.optInt("matchNumber", 101))
            put("category", km.optString("category"))
            put("stage", km.optString("stage"))
            put("blueName", km.optString("blueName")); put("blueClub", km.optString("blueClub"))
            put("redName", km.optString("redName")); put("redClub", km.optString("redClub"))
            put("winnerSide", side); put("winnerName", name); put("winnerClub", club)
            put("method", method); put("methodName", mName)
            put("blueScore", kl.optInt("blueScore")); put("redScore", kl.optInt("redScore"))
            put("blueRoundsWon", kl.optInt("blueRoundsWon")); put("redRoundsWon", kl.optInt("redRoundsWon"))
            put("roundResults", JSONArray(kl.getJSONArray("roundResults").toString()))
            put("hitLog", sliceArray(kl.getJSONArray("hitLog"), 60))
        }
        val oldH = k.getJSONArray("history")
        val newH = JSONArray()
        newH.put(histItem)
        for (i in 0 until min(oldH.length(), 249)) newH.put(oldH.get(i))
        k.put("history", newH)
        scheduleSave()
    }

    private fun sortRankings(arr: JSONArray): JSONArray {
        val list = (0 until arr.length()).map { arr.getJSONObject(it) }
            .sortedWith(compareByDescending<JSONObject> { it.optDouble("total", 0.0) }
                .thenByDescending { it.optDouble("pres", 0.0) }
                .thenByDescending { it.optDouble("rawTotal", it.optDouble("total", 0.0)) })
        return JSONArray().apply { list.forEach { put(it) } }
    }

    private fun saveRecognizedToRankings() {
        val rec = state.getJSONObject("recognized")
        val cur = rec.getJSONObject("current")
        val sett = rec.getJSONObject("settings")
        recalcPoomsae("recognized")
        val rTotCfg = sett.optInt("roundsTotal", 2)
        val curR = cur.optInt("round", 1)
        val liveSnap = JSONObject().apply {
            put("poomsae", cur.optString("poomsae"))
            put("acc", cur.optDouble("finalAccuracy"))
            put("pres", cur.optDouble("finalPresentation"))
            put("ded", cur.optDouble("deductions"))
            put("total", cur.optDouble("finalTotal"))
            put("rawTotal", cur.optDouble("rawTotal", cur.optDouble("finalTotal")))
        }
        val r1 = cur.optJSONObject("round1Result") ?: if (curR == 1) liveSnap else null
        val r2 = cur.optJSONObject("round2Result") ?: if (curR == 2) liveSnap else null
        val r3 = cur.optJSONObject("round3Result") ?: if (curR == 3) liveSnap else null
        val used = when (rTotCfg) {
            1 -> listOfNotNull(r1).ifEmpty { listOf(liveSnap) }
            2 -> listOfNotNull(r1, r2).ifEmpty { listOf(liveSnap) }
            else -> listOfNotNull(r1, r2, r3).ifEmpty { listOf(liveSnap) }
        }
        val n = used.size.toDouble()
        val tot = roundN(used.sumOf { it.optDouble("total") } / n, 3)
        val presAvg = roundN(used.sumOf { it.optDouble("pres") } / n, 3)
        val accAvg = roundN(used.sumOf { it.optDouble("acc") } / n, 3)
        val rawAvg = roundN(used.sumOf { it.optDouble("rawTotal", it.optDouble("total")) } / n, 3)
        val pLabel = used.joinToString(" / ") { it.optString("poomsae") }

        val entry = JSONObject().apply {
            put("id", UUID.randomUUID().toString().take(8))
            put("name", cur.optString("athleteName"))
            put("club", cur.optString("club"))
            put("ageCategory", cur.optString("ageCategory"))
            put("category", cur.optString("category"))
            put("poomsae", pLabel)
            put("r1", r1?.optDouble("total") ?: JSONObject.NULL)
            put("r2", if (rTotCfg >= 2 && r2 != null) r2.optDouble("total") else JSONObject.NULL)
            put("r3", if (rTotCfg >= 3 && r3 != null) r3.optDouble("total") else JSONObject.NULL)
            put("acc", accAvg); put("pres", presAvg); put("rawTotal", rawAvg)
            put("ded", cur.optDouble("deductions"))
            put("total", tot); put("ts", timeStr())
        }
        if (sett.optString("matchFormat") == "h2h") {
            val h2h = rec.getJSONObject("h2h")
            val side = cur.optString("side", "blue")
            h2h.put("${side}Name", cur.optString("athleteName"))
            h2h.put("${side}Club", cur.optString("club"))
            h2h.put("${side}Score1", entry.get("r1"))
            h2h.put("${side}Score2", entry.get("r2"))
            h2h.put("${side}Score3", entry.get("r3"))
            h2h.put("${side}PresAvg", presAvg)
            h2h.put("${side}Avg", tot)
        }
        val ranks = rec.getJSONArray("rankings")
        ranks.put(entry)
        rec.put("rankings", sortRankings(ranks))
        cur.put("revealed", true)
        scheduleSave()
    }

    fun assignJudge(deviceId: String, requested: String = "AUTO", deviceLabel: String = "Phone"): JSONObject = synchronized(lock) {
        val now = nowSec()
        val devKey = deviceId.trim().ifEmpty { UUID.randomUUID().toString().take(12) }
        val req = requested.trim().uppercase().ifEmpty { "AUTO" }
        val mode = state.optString("mode", "kyorugi")
        val prefMax = if (mode == "kyorugi") {
            state.getJSONObject("kyorugi").getJSONObject("settings").optInt("judgeCount", 3).coerceIn(1, 7)
        } else {
            state.getJSONObject(mode).getJSONObject("settings").optInt("judgeCount", 5).coerceIn(3, 7)
        }
        val slots = state.getJSONObject("judgeSlots")
        val online = state.getJSONObject("judgesOnline")
        val valid = setOf("J1", "J2", "J3", "J4", "J5", "J6", "J7")

        fun commitSlot(chosen: String): JSONObject {
            deviceToJudge[devKey] = chosen
            val lbl = judgeLabel(chosen)
            slots.put(chosen, JSONObject().apply {
                put("deviceId", devKey); put("label", lbl); put("device", deviceLabel); put("lastSeen", now); put("online", true)
            })
            online.put(chosen, JSONObject().apply { put("lastSeen", now); put("device", deviceLabel); put("label", lbl) })
            broadcastLocked()
            return JSONObject().apply { put("ok", true); put("judge", chosen); put("label", lbl); put("deviceId", devKey) }
        }

        if (req in valid) {
            val old = deviceToJudge[devKey]
            if (old != null && old != req && slots.optJSONObject(old)?.optString("deviceId") == devKey) slots.remove(old)
            return@synchronized commitSlot(req)
        }
        val existing = deviceToJudge[devKey]
        if (existing in valid) {
            val s = slots.optJSONObject(existing)
            if (s == null || s.optString("deviceId") == devKey) return@synchronized commitSlot(existing!!)
        }
        var chosen: String? = null
        for (cap in listOf(prefMax, 7)) {
            for (i in 1..cap) {
                val cand = "J$i"
                val info = slots.optJSONObject(cand)
                if (info == null || (now - info.optDouble("lastSeen", 0.0)) > 15.0) { chosen = cand; break }
            }
            if (chosen != null) break
        }
        if (chosen == null) {
            chosen = (1..7).map { "J$it" }.minByOrNull { slots.optJSONObject(it)?.optDouble("lastSeen", 0.0) ?: 0.0 } ?: "J1"
        }
        commitSlot(chosen)
    }

    fun handleJudgeHeartbeat(judge: String, device: String = "Referee", deviceId: String? = null) {
        synchronized(lock) {
            val now = nowSec()
            val lbl = judgeLabel(judge)
            state.getJSONObject("judgesOnline").put(judge, JSONObject().apply {
                put("lastSeen", now); put("device", device); put("label", lbl)
            })
            val slots = state.getJSONObject("judgeSlots")
            val existing = slots.optJSONObject(judge)
            if (existing != null) {
                existing.put("lastSeen", now); existing.put("online", true)
                if (!deviceId.isNullOrBlank()) existing.put("deviceId", deviceId)
            } else if (!deviceId.isNullOrBlank()) {
                deviceToJudge[deviceId] = judge
                slots.put(judge, JSONObject().apply {
                    put("deviceId", deviceId); put("label", lbl); put("device", device); put("lastSeen", now); put("online", true)
                })
            }
            broadcastLocked()
        }
    }

    fun handleKyorugiVote(judge: String, side: String, points: Int): JSONObject = synchronized(lock) {
        val now = nowSec()
        state.getJSONObject("judgesOnline").put(judge, JSONObject().apply {
            put("lastSeen", now); put("device", "Referee"); put("label", judgeLabel(judge))
        })
        val k = state.getJSONObject("kyorugi")
        val ks = k.getJSONObject("settings")
        val kl = k.getJSONObject("live")
        val reqCount = ks.optInt("consensusCount", 1).coerceIn(1, max(1, ks.optInt("judgeCount", 3)))

        if (kl.optBoolean("testMode", false)) {
            emitSound("beep")
            kl.getJSONArray("recentVotes").put(JSONObject().apply {
                put("judge", judge); put("side", side); put("points", points)
                put("awarded", false); put("test", true); put("matched", 1); put("required", 1); put("ts", now)
            })
            broadcastLocked()
            return@synchronized JSONObject().apply { put("ok", true); put("awarded", false); put("test", true) }
        }

        if (kl.optString("phase") == "finished" || (ks.optBoolean("lockWhenPaused", false) && kl.optString("phase") != "running")) {
            return@synchronized JSONObject().apply { put("ok", true); put("awarded", false); put("locked", true) }
        }

        var awarded = false
        var matched = 1
        if (reqCount <= 1) {
            pushUndo()
            applyVotePoints(kl, side, points, judgeLabel(judge))
            awarded = true
        } else {
            val winSec = max(0.3, ks.optDouble("consensusWindowMs", 1200.0) / 1000.0)
            pendingVotes.removeAll { (now - it.ts) > winSec }
            pendingVotes.removeAll { it.judge == judge && it.side == side && it.points == points }
            pendingVotes.add(PendingVote(judge, side, points, now))
            val matches = pendingVotes.filter { it.side == side && it.points == points }
            matched = matches.size
            if (matched >= reqCount) {
                pushUndo()
                val jStr = matches.map { judgeLabel(it.judge) }.toSortedSet().joinToString("+")
                pendingVotes.removeAll { it.side == side && it.points == points }
                applyVotePoints(kl, side, points, "Consensus: $jStr")
                awarded = true
            }
        }

        kl.getJSONArray("recentVotes").put(JSONObject().apply {
            put("judge", judge); put("side", side); put("points", points)
            put("awarded", awarded); put("matched", matched); put("required", reqCount); put("ts", now)
        })
        broadcastLocked()
        JSONObject().apply { put("ok", true); put("awarded", awarded); put("matched", matched); put("required", reqCount) }
    }

    private fun applyVotePoints(kl: JSONObject, side: String, pts: Int, source: String) {
        if (side == "blue") {
            kl.put("blueScore", max(0, kl.optInt("blueScore") + pts))
            if (pts >= 4) kl.put("blueTechPoints", kl.optInt("blueTechPoints") + pts)
            if (pts > 0) recordHitStat("blue", pts)
        } else if (side == "red") {
            kl.put("redScore", max(0, kl.optInt("redScore") + pts))
            if (pts >= 4) kl.put("redTechPoints", kl.optInt("redTechPoints") + pts)
            if (pts > 0) recordHitStat("red", pts)
        }
        emitSound("point")
        val sign = if (pts > 0) "+" else ""
        logHit("${side.uppercase()} $sign$pts PT ($source)", side, kind = "point", pts = pts)
        checkKyorugiAutoRules()
    }

    fun handleAction(payload: JSONObject): JSONObject = synchronized(lock) {
        val action = payload.optString("action", "")
        val k = state.getJSONObject("kyorugi")
        val kl = k.getJSONObject("live")
        val ks = k.getJSONObject("settings")
        val km = k.getJSONObject("match")

        when (action) {
            "set_mode" -> {
                val m = payload.optString("mode", "kyorugi")
                if (m in setOf("kyorugi", "recognized", "freestyle")) state.put("mode", m)
            }
            "update_brand" -> {
                val b = state.getJSONObject("brand")
                for (key in listOf("appName", "tournament", "mat")) {
                    if (payload.has(key)) {
                        var v = payload.optString(key, "").trim()
                        if (key == "mat" && v.isEmpty()) v = "COURT 1"
                        b.put(key, v)
                    }
                }
                scheduleSave()
            }
            "update_audio" -> {
                val a = state.getJSONObject("audio")
                if (payload.has("volume")) a.put("volume", payload.optDouble("volume", 1.8))
                if (payload.has("buzzerStyle")) a.put("buzzerStyle", payload.optString("buzzerStyle", "arena"))
                if (payload.has("muted")) a.put("muted", payload.optBoolean("muted", false))
                if (payload.optBoolean("test", false)) emitSound("buzzer")
                scheduleSave()
            }
            "set_preferred_ip" -> NetUtils.setPreferredIp(payload.optString("ip", ""))
            "toggle_tv_standby" -> state.put("tvStandby", if (payload.has("show")) payload.optBoolean("show") else !state.optBoolean("tvStandby", false))
            "toggle_qr_tv" -> state.put("showQrOnTv", if (payload.has("show")) payload.optBoolean("show") else !state.optBoolean("showQrOnTv", false))
            "set_poomsae_tv_view" -> {
                val v = payload.optString("view", "score")
                if (v in setOf("score", "leaderboard", "queue", "podium")) state.put("poomsaeTvView", v)
            }
            "reset_judge_slots" -> {
                deviceToJudge.clear()
                state.put("judgeSlots", JSONObject())
                state.put("judgesOnline", JSONObject())
            }

            // ---- KYORUGI ----
            "kyorugi_undo" -> {
                if (undoStack.isNotEmpty()) {
                    val prev = undoStack.removeAt(undoStack.lastIndex)
                    prev.put("recentVotes", JSONArray())
                    k.put("live", prev)
                    emitSound("beep")
                }
            }
            "kyorugi_settings" -> {
                payload.optJSONObject("settings")?.let { s ->
                    val it = s.keys()
                    while (it.hasNext()) {
                        val key = it.next()
                        if (ks.has(key)) ks.put(key, s.get(key))
                    }
                }
                if (kl.optString("phase") == "idle") {
                    kl.put("timeLeft", ks.optInt("roundDuration", 120))
                    kl.put("restLeft", ks.optInt("restDuration", 60))
                    kl.put("kyeshiLeft", ks.optInt("kyeshiDuration", 60))
                    kl.put("blueIvr", ks.optInt("ivrQuota", 1))
                    kl.put("redIvr", ks.optInt("ivrQuota", 1))
                }
                scheduleSave()
            }
            "kyorugi_apply_preset" -> {
                KYORUGI_PRESETS[payload.optString("preset")]?.let { pr ->
                    ks.put("ruleSystem", pr.ruleSystem); ks.put("roundsTotal", pr.roundsTotal)
                    ks.put("roundDuration", pr.roundDuration); ks.put("restDuration", pr.restDuration)
                    ks.put("ptgLimit", pr.ptgLimit); ks.put("gamjeomLimit", pr.gamjeomLimit)
                    ks.put("advBodyPoints", pr.advBodyPoints); ks.put("advHeadPoints", pr.advHeadPoints)
                    if (kl.optString("phase") == "idle") {
                        kl.put("timeLeft", pr.roundDuration); kl.put("restLeft", pr.restDuration)
                    }
                    scheduleSave()
                }
            }
            "kyorugi_setup" -> {
                payload.optJSONObject("match")?.let { m ->
                    val it = m.keys()
                    while (it.hasNext()) {
                        val key = it.next()
                        if (km.has(key)) km.put(key, m.get(key))
                    }
                }
                scheduleSave()
            }
            "kyorugi_flip" -> {
                km.put("flipped", !km.optBoolean("flipped", false))
                scheduleSave()
            }
            "kyorugi_start" -> {
                val ph = kl.optString("phase")
                if (ph == "finished") return@synchronized JSONObject().apply { put("ok", false); put("error", "Match finished") }
                kl.put("testMode", false); kl.put("doctorCall", false)
                if (ph == "idle" || ph == "rest") {
                    val pre = ks.optInt("preCountdown", 3)
                    if (pre > 0) {
                        kl.put("phase", "precountdown"); kl.put("preCountLeft", pre); emitSound("beep")
                    } else {
                        kl.put("phase", "running"); emitSound("gong"); logHit("Round ${kl.optInt("round", 1)} STARTED")
                    }
                } else if (ph in setOf("paused", "kyeshi", "ivr", "round_end")) {
                    kl.put("phase", "running"); kl.put("ivrRequest", JSONObject.NULL); emitSound("gong"); logHit("Match Resumed (Kye-sok)")
                }
            }
            "kyorugi_pause" -> {
                if (kl.optString("phase") in setOf("running", "precountdown", "rest", "kyeshi")) {
                    kl.put("phase", "paused"); emitSound("beep"); logHit("Clock Paused (Kal-yeo)")
                }
            }
            "kyorugi_adjust_time" -> {
                val delta = payload.optInt("delta", 0)
                when (kl.optString("phase")) {
                    "rest" -> kl.put("restLeft", max(0, kl.optInt("restLeft") + delta))
                    "kyeshi" -> kl.put("kyeshiLeft", max(0, kl.optInt("kyeshiLeft") + delta))
                    else -> kl.put("timeLeft", max(0, kl.optInt("timeLeft") + delta))
                }
            }
            "kyorugi_set_time" -> {
                val secs = max(0, payload.optInt("seconds", 120))
                when (kl.optString("phase")) {
                    "rest" -> kl.put("restLeft", secs)
                    "kyeshi" -> kl.put("kyeshiLeft", secs)
                    else -> kl.put("timeLeft", secs)
                }
            }
            "kyorugi_direct_edit" -> {
                pushUndo()
                for (f in listOf("blueScore", "redScore", "blueGamjeom", "redGamjeom", "blueRoundsWon", "redRoundsWon", "round")) {
                    if (payload.has(f)) kl.put(f, max(0, payload.optInt(f)))
                }
                logHit("Manual Jury Desk Edit Applied")
            }
            "kyorugi_kyeshi" -> {
                kl.put("phase", "kyeshi"); kl.put("kyeshiLeft", ks.optInt("kyeshiDuration", 60))
                emitSound("warn10"); logHit("Kye-shi (Medical Timeout) started")
            }
            "kyorugi_doctor_call" -> {
                val active = if (payload.has("active")) payload.optBoolean("active") else !kl.optBoolean("doctorCall", false)
                kl.put("doctorCall", active)
                if (active) {
                    kl.put("phase", "kyeshi"); kl.put("kyeshiLeft", ks.optInt("kyeshiDuration", 60))
                    emitSound("ivr"); logHit("DOCTOR CALLED TO COURT (Kye-shi 60s Started)")
                } else {
                    if (kl.optString("phase") == "kyeshi") kl.put("phase", "paused")
                    emitSound("beep"); logHit("Doctor Call Cleared")
                }
            }
            "kyorugi_test_mode" -> {
                val en = if (payload.has("enabled")) payload.optBoolean("enabled") else !kl.optBoolean("testMode", false)
                kl.put("testMode", en)
                if (en && kl.optString("phase") == "running") kl.put("phase", "paused")
                emitSound("beep")
                logHit("Judge Test Mode ${if (en) "ENABLED" else "DISABLED"}")
            }
            "kyorugi_knockdown" -> {
                if (kl.optBoolean("knockdownActive", false)) {
                    kl.put("knockdownActive", false); logHit("Knockdown count stopped at ${kl.optInt("knockdownCount")}")
                } else {
                    kl.put("knockdownActive", true); kl.put("knockdownCount", 0)
                    if (kl.optString("phase") == "running") kl.put("phase", "paused")
                    emitSound("beep"); logHit("Knockdown 10-Count started")
                }
            }
            "kyorugi_point" -> {
                pushUndo()
                val side = payload.optString("side", "blue")
                val pts = payload.optInt("points", 1)
                val src = payload.optString("source", "Jury Desk")
                applyVotePoints(kl, side, pts, src)
            }
            "kyorugi_gamjeom" -> {
                pushUndo()
                val side = payload.optString("side", "blue")
                val delta = payload.optInt("delta", 1)
                val reason = payload.optString("reason", "").trim()
                val rTxt = if (reason.isNotEmpty()) " [$reason]" else ""
                if (side == "blue") {
                    val nv = max(0, kl.optInt("blueGamjeom") + delta)
                    val diff = nv - kl.optInt("blueGamjeom")
                    kl.put("blueGamjeom", nv); kl.put("redScore", max(0, kl.optInt("redScore") + diff))
                    logHit("BLUE Gam-jeom ${if (diff > 0) "+1 (RED +1 PT)" else "-1"}$rTxt", "blue", kind = "gamjeom", pts = diff)
                } else if (side == "red") {
                    val nv = max(0, kl.optInt("redGamjeom") + delta)
                    val diff = nv - kl.optInt("redGamjeom")
                    kl.put("redGamjeom", nv); kl.put("blueScore", max(0, kl.optInt("blueScore") + diff))
                    logHit("RED Gam-jeom ${if (diff > 0) "+1 (BLUE +1 PT)" else "-1"}$rTxt", "red", kind = "gamjeom", pts = diff)
                }
                emitSound("gamjeom")
                checkKyorugiAutoRules()
            }
            "kyorugi_void_log" -> {
                val lid = payload.optString("id")
                val oldLog = kl.getJSONArray("hitLog")
                var target: JSONObject? = null
                val newLog = JSONArray()
                for (i in 0 until oldLog.length()) {
                    val item = oldLog.getJSONObject(i)
                    if (target == null && item.optString("id") == lid) target = item else newLog.put(item)
                }
                target?.let { t ->
                    pushUndo()
                    kl.put("hitLog", newLog)
                    if (t.optInt("round", -1) == kl.optInt("round", 1)) {
                        val kind = t.optString("kind")
                        val side = t.optString("side")
                        val pts = t.optInt("pts", 0)
                        if (kind == "point" && pts != 0) {
                            if (side == "blue") {
                                kl.put("blueScore", max(0, kl.optInt("blueScore") - pts))
                                if (pts >= 4) kl.put("blueTechPoints", max(0, kl.optInt("blueTechPoints") - pts))
                                if (pts > 0) recordHitStat("blue", pts, -1)
                            } else if (side == "red") {
                                kl.put("redScore", max(0, kl.optInt("redScore") - pts))
                                if (pts >= 4) kl.put("redTechPoints", max(0, kl.optInt("redTechPoints") - pts))
                                if (pts > 0) recordHitStat("red", pts, -1)
                            }
                        } else if (kind == "gamjeom" && pts > 0) {
                            if (side == "blue") {
                                kl.put("blueGamjeom", max(0, kl.optInt("blueGamjeom") - pts))
                                kl.put("redScore", max(0, kl.optInt("redScore") - pts))
                            } else if (side == "red") {
                                kl.put("redGamjeom", max(0, kl.optInt("redGamjeom") - pts))
                                kl.put("blueScore", max(0, kl.optInt("blueScore") - pts))
                            }
                        }
                    }
                    emitSound("beep")
                }
            }
            "kyorugi_ivr_adjust" -> {
                val side = payload.optString("side", "blue")
                val delta = payload.optInt("delta", 1)
                val key = if (side == "blue") "blueIvr" else "redIvr"
                kl.put(key, (kl.optInt(key) + delta).coerceIn(0, 5))
            }
            "kyorugi_ivr_request" -> {
                val side = payload.optString("side", "blue")
                val reason = payload.optString("reason", "Head Kick / Technical Review")
                val key = if (side == "blue") "blueIvr" else "redIvr"
                if (kl.optInt(key, 0) > 0) {
                    kl.put("phase", "ivr")
                    kl.put("ivrRequest", JSONObject().apply { put("side", side); put("reason", reason) })
                    emitSound("ivr"); logHit("IVR REQUESTED by ${side.uppercase()}: $reason", side)
                } else return@synchronized JSONObject().apply { put("ok", false); put("error", "0 IVR cards remaining") }
            }
            "kyorugi_ivr_resolve" -> {
                val acc = payload.optBoolean("accepted", true)
                kl.optJSONObject("ivrRequest")?.let { req ->
                    val side = req.optString("side", "blue")
                    if (!acc) {
                        val key = if (side == "blue") "blueIvr" else "redIvr"
                        kl.put(key, max(0, kl.optInt(key) - 1))
                    }
                    logHit("IVR ${if (acc) "ACCEPTED (Card Retained)" else "REJECTED (Card Lost)"} for ${side.uppercase()}", side)
                    kl.put("ivrRequest", JSONObject.NULL); kl.put("phase", "paused"); emitSound("beep")
                }
            }
            "kyorugi_ok_end" -> {
                when (payload.optString("endType", "round")) {
                    "round" -> { pushUndo(); kl.put("timeLeft", 0); handleKyorugiRoundEnd() }
                    "match" -> {
                        pushUndo()
                        var side = payload.optString("side", "")
                        var method = payload.optString("method", "PTF")
                        if (side.isEmpty()) {
                            val br = kl.optInt("blueRoundsWon"); val rr = kl.optInt("redRoundsWon")
                            val bs = kl.optInt("blueScore"); val rs = kl.optInt("redScore")
                            when {
                                br != rr -> side = if (br > rr) "blue" else "red"
                                bs != rs -> side = if (bs > rs) "blue" else "red"
                                kl.optInt("blueTechPoints") != kl.optInt("redTechPoints") -> {
                                    side = if (kl.optInt("blueTechPoints") > kl.optInt("redTechPoints")) "blue" else "red"; method = "SUP"
                                }
                                else -> { side = if (kl.optInt("blueGamjeom") <= kl.optInt("redGamjeom")) "blue" else "red"; method = "SUP" }
                            }
                        }
                        declareKyorugiWinner(side, method)
                    }
                    "next" -> {
                        if (kl.isNull("winner") && (kl.optInt("blueScore") > 0 || kl.optInt("redScore") > 0 || kl.optInt("blueRoundsWon") > 0 || kl.optInt("redRoundsWon") > 0)) {
                            val side = if (kl.optInt("blueRoundsWon") > kl.optInt("redRoundsWon") || (kl.optInt("blueRoundsWon") == kl.optInt("redRoundsWon") && kl.optInt("blueScore") >= kl.optInt("redScore"))) "blue" else "red"
                            declareKyorugiWinner(side, "PTF")
                        }
                        return@synchronized handleAction(JSONObject().apply { put("action", "kyorugi_reset_match"); put("nextMatch", true) })
                    }
                }
            }
            "kyorugi_round_winner" -> { pushUndo(); finishRoundBestOf3(payload.optString("side", "blue"), payload.optString("method", "SUP")) }
            "kyorugi_declare_winner" -> { pushUndo(); declareKyorugiWinner(payload.optString("side", "blue"), payload.optString("method", "PTF")) }
            "kyorugi_undo_winner" -> { kl.put("winner", JSONObject.NULL); kl.put("phase", "paused"); logHit("Winner declaration undone by Jury Desk") }
            "kyorugi_toggle_winner_overlay" -> {
                kl.optJSONObject("winner")?.let { w -> w.put("showOverlay", !w.optBoolean("showOverlay", true)) }
            }
            "kyorugi_golden_point" -> {
                pushUndo()
                kl.put("winner", JSONObject.NULL); kl.put("round", ks.optInt("roundsTotal", 3) + 1)
                kl.put("blueScore", 0); kl.put("redScore", 0); kl.put("blueGamjeom", 0); kl.put("redGamjeom", 0)
                kl.put("timeLeft", ks.optInt("goldenPointDuration", 60)); kl.put("phase", "idle")
                logHit("Golden Point Round (GDP) Prepared")
            }
            "kyorugi_reset_round" -> {
                pushUndo()
                kl.put("phase", "idle"); kl.put("timeLeft", ks.optInt("roundDuration", 120))
                kl.put("blueScore", 0); kl.put("redScore", 0); kl.put("blueGamjeom", 0); kl.put("redGamjeom", 0)
                kl.put("blueTechPoints", 0); kl.put("redTechPoints", 0)
                kl.put("roundBlueHits", emptyHits()); kl.put("roundRedHits", emptyHits()); kl.put("doctorCall", false)
                logHit("Round ${kl.optInt("round", 1)} reset")
            }
            "kyorugi_reset_match" -> {
                if (payload.optBoolean("nextMatch", false)) {
                    val q = k.getJSONArray("queue")
                    if (q.length() > 0) {
                        val nxt = q.getJSONObject(0)
                        k.put("queue", removeIdx(q, 0))
                        mergeObj(km, nxt)
                    } else km.put("matchNumber", km.optInt("matchNumber", 101) + 1)
                }
                undoStack.clear(); pendingVotes.clear()
                k.put("live", JSONObject().apply {
                    put("round", 1); put("phase", "idle"); put("preCountLeft", 0)
                    put("timeLeft", ks.optInt("roundDuration", 120)); put("restLeft", ks.optInt("restDuration", 60))
                    put("kyeshiLeft", ks.optInt("kyeshiDuration", 60)); put("knockdownActive", false); put("knockdownCount", 0)
                    put("blueScore", 0); put("redScore", 0); put("blueGamjeom", 0); put("redGamjeom", 0)
                    put("blueRoundsWon", 0); put("redRoundsWon", 0); put("blueTechPoints", 0); put("redTechPoints", 0)
                    put("blueHits", emptyHits()); put("redHits", emptyHits())
                    put("roundBlueHits", emptyHits()); put("roundRedHits", emptyHits())
                    put("testMode", false); put("doctorCall", false); put("passivitySide", JSONObject.NULL)
                    put("blueIvr", ks.optInt("ivrQuota", 1)); put("redIvr", ks.optInt("ivrQuota", 1))
                    put("ivrRequest", JSONObject.NULL); put("roundResults", JSONArray())
                    put("winner", JSONObject.NULL); put("hitLog", JSONArray()); put("recentVotes", JSONArray()); put("canUndo", false)
                })
                scheduleSave()
            }
            "kyorugi_queue_add" -> {
                payload.optJSONObject("item")?.let { k.getJSONArray("queue").put(it); scheduleSave() }
            }
            "kyorugi_queue_bulk_add" -> {
                val items = payload.optJSONArray("items") ?: JSONArray()
                val q = k.getJSONArray("queue")
                val baseNum = km.optInt("matchNumber", 101) + q.length()
                var added = 0
                for (i in 0 until items.length()) {
                    val it = items.optJSONObject(i) ?: continue
                    val bn = it.optString("blueName", "").trim(); val rn = it.optString("redName", "").trim()
                    if (bn.isEmpty() && rn.isEmpty()) continue
                    val age = it.optString("ageCategory", km.optString("ageCategory", "Senior (18+)")).trim()
                    val wt = it.optString("weightCategory", "").trim()
                    val cat = it.optString("category", if (wt.isNotEmpty()) "$age $wt" else age).trim()
                    val mnum = it.optString("matchNumber", "").toIntOrNull() ?: (baseNum + added + 1)
                    q.put(JSONObject().apply {
                        put("matchNumber", mnum); put("stage", it.optString("stage", "ELIMINATION").trim())
                        put("ageCategory", age); put("weightCategory", wt); put("category", cat)
                        put("blueName", bn.ifEmpty { "ATHLETE BLUE" }); put("blueClub", it.optString("blueClub", "").trim())
                        put("redName", rn.ifEmpty { "ATHLETE RED" }); put("redClub", it.optString("redClub", "").trim())
                    })
                    added++
                }
                scheduleSave(); broadcastLocked()
                return@synchronized JSONObject().apply { put("ok", true); put("added", added); put("totalQueue", q.length()) }
            }
            "kyorugi_queue_load" -> {
                val idx = payload.optInt("index", -1)
                val q = k.getJSONArray("queue")
                if (idx in 0 until q.length()) {
                    mergeObj(km, q.getJSONObject(idx))
                    k.put("queue", removeIdx(q, idx))
                    return@synchronized handleAction(JSONObject().apply { put("action", "kyorugi_reset_match"); put("nextMatch", false) })
                }
            }
            "kyorugi_queue_remove" -> {
                val idx = payload.optInt("index", -1)
                val q = k.getJSONArray("queue")
                if (idx in 0 until q.length()) { k.put("queue", removeIdx(q, idx)); scheduleSave() }
            }
            "kyorugi_history_delete" -> {
                val hid = payload.optString("id")
                val old = k.getJSONArray("history")
                val next = JSONArray()
                for (i in 0 until old.length()) if (old.getJSONObject(i).optString("id") != hid) next.put(old.get(i))
                k.put("history", next); scheduleSave()
            }
            "kyorugi_history_show_winner" -> {
                val hid = payload.optString("id")
                val hist = k.getJSONArray("history")
                for (i in 0 until hist.length()) {
                    val h = hist.getJSONObject(i)
                    if (h.optString("id") == hid) {
                        kl.put("winner", JSONObject().apply {
                            put("side", h.optString("winnerSide")); put("name", h.optString("winnerName"))
                            put("club", h.optString("winnerClub")); put("method", h.optString("method"))
                            put("methodName", h.optString("methodName"))
                            put("blueScore", h.optInt("blueScore")); put("redScore", h.optInt("redScore"))
                            put("blueRoundsWon", h.optInt("blueRoundsWon")); put("redRoundsWon", h.optInt("redRoundsWon"))
                            put("showOverlay", true)
                        })
                        break
                    }
                }
            }

            // ---- POOMSAE ----
            "poomsae_settings" -> {
                val pm = payload.optString("mode", "recognized")
                if (pm in setOf("recognized", "freestyle")) {
                    val sObj = state.getJSONObject(pm).getJSONObject("settings")
                    val oldJc = sObj.optInt("judgeCount", 5)
                    payload.optJSONObject("settings")?.let { mergeObj(sObj, it) }
                    if (pm == "recognized" && state.getJSONObject("recognized").getJSONObject("current").optString("phase") == "idle") {
                        val rc = state.getJSONObject("recognized").getJSONObject("current")
                        rc.put("timeLeft", sObj.optInt("roundDuration", 90))
                        rc.put("restLeft", sObj.optInt("restDuration", 30))
                    }
                    if (pm == "freestyle" && !state.getJSONObject("freestyle").getJSONObject("current").optBoolean("timerRunning", false)) {
                        val fc = state.getJSONObject("freestyle").getJSONObject("current")
                        fc.put("timer", if (sObj.optString("timerDirection") == "reverse") sObj.optInt("timeMax", 100) else 0)
                    }
                    if (sObj.optInt("judgeCount", 5) != oldJc) initPoomsaeJudges(pm) else recalcPoomsae(pm)
                    scheduleSave()
                }
            }
            "poomsae_setup" -> {
                val pm = payload.optString("mode", "recognized")
                if (pm in setOf("recognized", "freestyle")) {
                    val cur = state.getJSONObject(pm).getJSONObject("current")
                    payload.optJSONObject("current")?.let { mergeObj(cur, it) }
                    if (pm == "recognized") {
                        val rr = cur.optInt("round", 1)
                        cur.put("poomsae", cur.optString("poomsae$rr", cur.optString("poomsae1")))
                        payload.optJSONObject("h2h")?.let { mergeObj(state.getJSONObject("recognized").getJSONObject("h2h"), it) }
                    }
                }
            }
            "poomsae_timer" -> {
                val pm = payload.optString("mode", "recognized")
                val cmd = payload.optString("cmd", "start")
                val cur = state.getJSONObject(pm).getJSONObject("current")
                val sett = state.getJSONObject(pm).getJSONObject("settings")
                if (pm == "recognized") {
                    when (cmd) {
                        "start" -> {
                            val ph = cur.optString("phase")
                            if (ph == "idle" || ph == "rest") {
                                val pre = sett.optInt("preCountdown", 3)
                                if (pre > 0) { cur.put("phase", "precountdown"); cur.put("preCountLeft", pre); emitSound("beep") }
                                else { cur.put("phase", "running"); emitSound("gong") }
                            } else if (ph == "paused") { cur.put("phase", "running"); emitSound("beep") }
                        }
                        "stop" -> if (cur.optString("phase") in setOf("running", "precountdown", "rest")) { cur.put("phase", "paused"); emitSound("beep") }
                        "reset" -> {
                            cur.put("phase", "idle"); cur.put("timeLeft", sett.optInt("roundDuration", 90)); cur.put("restLeft", sett.optInt("restDuration", 30))
                        }
                    }
                } else {
                    when (cmd) {
                        "start" -> {
                            val pre = sett.optInt("preCountdown", 0)
                            if (cur.optString("phase") == "idle" && pre > 0) { cur.put("phase", "precountdown"); cur.put("preCountLeft", pre); emitSound("beep") }
                            else { cur.put("phase", "running"); cur.put("timerRunning", true); emitSound("beep") }
                        }
                        "stop" -> { cur.put("timerRunning", false); cur.put("phase", "paused"); emitSound("beep") }
                        "reset" -> {
                            cur.put("timerRunning", false); cur.put("phase", "idle")
                            cur.put("timer", if (sett.optString("timerDirection") == "reverse") sett.optInt("timeMax", 100) else 0)
                        }
                    }
                }
            }
            "poomsae_adjust_time" -> {
                val pm = payload.optString("mode", "recognized")
                val delta = payload.optInt("delta", 0)
                if (pm == "recognized") {
                    val rc = state.getJSONObject("recognized").getJSONObject("current")
                    if (rc.optString("phase") == "rest") rc.put("restLeft", max(0, rc.optInt("restLeft") + delta))
                    else rc.put("timeLeft", max(0, rc.optInt("timeLeft") + delta))
                } else {
                    val fc = state.getJSONObject("freestyle").getJSONObject("current")
                    fc.put("timer", max(0, fc.optInt("timer") + delta))
                }
            }
            "poomsae_switch_round" -> {
                val rc = state.getJSONObject("recognized").getJSONObject("current")
                val rs = state.getJSONObject("recognized").getJSONObject("settings")
                val rTot = rs.optInt("roundsTotal", 2).coerceIn(1, 3)
                val curR = rc.optInt("round", 1)
                val targetR = payload.optInt("round", 1).coerceIn(1, rTot)
                if (targetR > curR && rc.isNull("round${curR}Result")) {
                    recalcPoomsae("recognized")
                    rc.put("round${curR}Result", JSONObject().apply {
                        put("poomsae", rc.optString("poomsae$curR", rc.optString("poomsae")))
                        put("acc", rc.optDouble("finalAccuracy")); put("pres", rc.optDouble("finalPresentation"))
                        put("ded", rc.optDouble("deductions")); put("total", rc.optDouble("finalTotal"))
                        put("rawTotal", rc.optDouble("rawTotal", rc.optDouble("finalTotal")))
                    })
                }
                rc.put("round", targetR); rc.put("poomsae", rc.optString("poomsae$targetR", rc.optString("poomsae1")))
                rc.put("phase", "idle"); rc.put("timeLeft", rs.optInt("roundDuration", 90)); rc.put("restLeft", rs.optInt("restDuration", 30))
                rc.put("deductions", 0.0); rc.put("revealed", false); rc.put("resetSeq", rc.optInt("resetSeq", 1) + 1)
                initPoomsaeJudges("recognized")
            }
            "poomsae_reset_round" -> {
                val pm = payload.optString("mode", "recognized")
                val cur = state.getJSONObject(pm).getJSONObject("current")
                val sett = state.getJSONObject(pm).getJSONObject("settings")
                cur.put("phase", "idle"); cur.put("deductions", 0.0); cur.put("revealed", false); cur.put("resetSeq", cur.optInt("resetSeq", 1) + 1)
                if (pm == "recognized") {
                    cur.put("round${cur.optInt("round", 1)}Result", JSONObject.NULL)
                    cur.put("timeLeft", sett.optInt("roundDuration", 90)); cur.put("restLeft", sett.optInt("restDuration", 30))
                } else {
                    cur.put("timerRunning", false)
                    cur.put("timer", if (sett.optString("timerDirection") == "reverse") sett.optInt("timeMax", 100) else 0)
                    cur.put("deductionLog", JSONArray())
                }
                initPoomsaeJudges(pm); emitSound("beep")
            }
            "poomsae_prev_athlete" -> {
                val rec = state.getJSONObject("recognized")
                val stack = rec.getJSONArray("previousStack")
                if (stack.length() == 0) return@synchronized JSONObject().apply { put("ok", false); put("error", "No previous athlete") }
                val cur = rec.getJSONObject("current")
                if (cur.optString("athleteName", "").isNotBlank()) {
                    val backItem = JSONObject().apply {
                        put("id", UUID.randomUUID().toString().take(8))
                        for (fld in listOf("athleteName", "club", "ageCategory", "weightCategory", "category", "poomsae1", "poomsae2", "poomsae3", "side")) {
                            put(fld, cur.optString(fld, ""))
                        }
                    }
                    val oldQ = rec.getJSONArray("queue")
                    val newQ = JSONArray().apply { put(backItem); for (i in 0 until oldQ.length()) put(oldQ.get(i)) }
                    rec.put("queue", newQ)
                }
                val prevSnap = JSONObject(stack.getJSONObject(stack.length() - 1).toString())
                rec.put("previousStack", removeIdx(stack, stack.length() - 1))
                prevSnap.put("resetSeq", cur.optInt("resetSeq", 1) + 1)
                rec.put("current", prevSnap)
                rec.put("winner", JSONObject.NULL)
                recalcPoomsae("recognized"); emitSound("beep"); scheduleSave()
            }
            "poomsae_reset_match" -> {
                val pm = payload.optString("mode", "recognized")
                val obj = state.getJSONObject(pm)
                val cur = obj.getJSONObject("current")
                val sett = obj.getJSONObject("settings")
                cur.put("resetSeq", cur.optInt("resetSeq", 1) + 1); cur.put("phase", "idle"); cur.put("deductions", 0.0); cur.put("revealed", false)
                if (pm == "recognized") {
                    cur.put("round", 1); cur.put("poomsae", cur.optString("poomsae1"))
                    cur.put("timeLeft", sett.optInt("roundDuration", 90)); cur.put("restLeft", sett.optInt("restDuration", 30))
                    cur.put("round1Result", JSONObject.NULL); cur.put("round2Result", JSONObject.NULL); cur.put("round3Result", JSONObject.NULL)
                    cur.put("combinedAvg", JSONObject.NULL); cur.put("combinedPresAvg", JSONObject.NULL); cur.put("combinedRawAvg", JSONObject.NULL)
                    val h2h = obj.getJSONObject("h2h")
                    for (fld in listOf("blueScore1", "blueScore2", "blueScore3", "blueAvg", "redScore1", "redScore2", "redScore3", "redAvg")) h2h.put(fld, JSONObject.NULL)
                    h2h.put("bluePresAvg", 0.0); h2h.put("redPresAvg", 0.0)
                    obj.put("rankings", JSONArray())
                    obj.put("previousStack", JSONArray())
                    scheduleSave()
                } else {
                    cur.put("timerRunning", false)
                    cur.put("timer", if (sett.optString("timerDirection") == "reverse") sett.optInt("timeMax", 100) else 0)
                    cur.put("deductionLog", JSONArray())
                    if (payload.optBoolean("clearRankings", false)) { obj.put("rankings", JSONArray()); scheduleSave() }
                }
                obj.put("winner", JSONObject.NULL); initPoomsaeJudges(pm); emitSound("beep")
            }
            "poomsae_ok_end" -> {
                val pm = payload.optString("mode", "recognized")
                if (pm == "recognized") {
                    val rec = state.getJSONObject("recognized")
                    val rc = rec.getJSONObject("current")
                    val rs = rec.getJSONObject("settings")
                    val rTot = rs.optInt("roundsTotal", 2).coerceIn(1, 3)
                    val curR = rc.optInt("round", 1)
                    recalcPoomsae("recognized")
                    val snap = JSONObject().apply {
                        put("poomsae", rc.optString("poomsae"))
                        put("acc", rc.optDouble("finalAccuracy")); put("pres", rc.optDouble("finalPresentation"))
                        put("ded", rc.optDouble("deductions")); put("total", rc.optDouble("finalTotal"))
                        put("rawTotal", rc.optDouble("rawTotal", rc.optDouble("finalTotal")))
                    }
                    if (curR < rTot) {
                        val donePh = "round${curR}_done"
                        if (rc.optString("phase") == donePh) {
                            val nxtR = curR + 1
                            rc.put("round", nxtR); rc.put("poomsae", rc.optString("poomsae$nxtR", rc.optString("poomsae1")))
                            rc.put("timeLeft", rs.optInt("roundDuration", 90)); rc.put("restLeft", rs.optInt("restDuration", 30))
                            rc.put("deductions", 0.0); rc.put("revealed", false)
                            rc.put("phase", if (rs.optInt("restDuration", 30) > 0) "rest" else "idle")
                            rc.put("resetSeq", rc.optInt("resetSeq", 1) + 1)
                            initPoomsaeJudges("recognized"); emitSound("beep")
                        } else {
                            rc.put("round${curR}Result", snap); rc.put("phase", donePh); rc.put("revealed", true)
                            if (rs.optString("matchFormat") == "h2h") {
                                val h2h = rec.getJSONObject("h2h")
                                val side = rc.optString("side", "blue")
                                h2h.put("${side}Name", rc.optString("athleteName")); h2h.put("${side}Club", rc.optString("club"))
                                h2h.put("${side}Score$curR", snap.optDouble("total"))
                            }
                            recalcPoomsae("recognized"); emitSound("gong")
                        }
                    } else {
                        rc.put("round${curR}Result", snap); rc.put("phase", "finished"); rc.put("revealed", true)
                        recalcPoomsae("recognized"); saveRecognizedToRankings(); emitSound("victory")
                    }
                } else {
                    val fs = state.getJSONObject("freestyle")
                    val fc = fs.getJSONObject("current")
                    fc.put("timerRunning", false); fc.put("phase", "finished"); recalcPoomsae("freestyle")
                    val entry = JSONObject().apply {
                        put("id", UUID.randomUUID().toString().take(8))
                        put("name", fc.optString("athleteName")); put("club", fc.optString("club"))
                        put("category", fc.optString("category")); put("musicFile", fc.optString("musicFile"))
                        put("tech", fc.optDouble("finalTech")); put("pres", fc.optDouble("finalPres"))
                        put("ded", fc.optDouble("deductions")); put("total", fc.optDouble("finalTotal")); put("ts", timeStr())
                    }
                    val ranks = fs.getJSONArray("rankings"); ranks.put(entry)
                    fs.put("rankings", sortRankings(ranks)); fc.put("revealed", true); emitSound("victory"); scheduleSave()
                }
            }
            "poomsae_deduction" -> {
                val pm = payload.optString("mode", "recognized")
                val cur = state.getJSONObject(pm).getJSONObject("current")
                val step = state.getJSONObject(pm).getJSONObject("settings").optDouble("penaltyStep", 0.3)
                val delta = payload.optDouble("delta", step)
                val reason = payload.optString("reason", "WT Deduction")
                cur.put("deductions", roundN(max(0.0, cur.optDouble("deductions", 0.0) + delta), 2))
                if (pm == "freestyle") {
                    val dlog = cur.getJSONArray("deductionLog")
                    if (delta > 0) dlog.put(String.format(Locale.US, "-%.1f (%s)", delta, reason))
                    else if (delta < 0 && dlog.length() > 0) cur.put("deductionLog", removeIdx(dlog, dlog.length() - 1))
                }
                recalcPoomsae(pm); emitSound("gamjeom")
            }
            "poomsae_reveal" -> {
                val pm = payload.optString("mode", "recognized")
                val cur = state.getJSONObject(pm).getJSONObject("current")
                val nv = !cur.optBoolean("revealed", false)
                cur.put("revealed", nv)
                if (nv) emitSound("gong")
            }
            "poomsae_save_ranking" -> {
                val pm = payload.optString("mode", "recognized")
                if (pm == "recognized") { saveRecognizedToRankings(); emitSound("victory") }
                else return@synchronized handleAction(JSONObject().apply { put("action", "poomsae_ok_end"); put("mode", "freestyle") })
            }
            "poomsae_h2h_winner" -> {
                val rec = state.getJSONObject("recognized")
                val h = rec.getJSONObject("h2h")
                if (!h.isNull("blueAvg") || !h.isNull("redAvg")) {
                    val bv = h.optDouble("blueAvg", 0.0); val rv = h.optDouble("redAvg", 0.0)
                    val blueWins = bv > rv || (bv == rv && h.optDouble("bluePresAvg", 0.0) >= h.optDouble("redPresAvg", 0.0))
                    rec.put("winner", JSONObject().apply {
                        put("side", if (blueWins) "blue" else "red")
                        put("name", h.optString(if (blueWins) "blueName" else "redName"))
                        put("club", h.optString(if (blueWins) "blueClub" else "redClub"))
                        put("category", rec.getJSONObject("current").optString("category"))
                        put("score", if (blueWins) bv else rv)
                        put("subtitle", String.format(Locale.US, "H2H FINAL — CHUNG %.3f vs HONG %.3f", bv, rv))
                        put("showOverlay", true)
                    })
                    emitSound("victory")
                }
            }
            "poomsae_h2h_reset" -> {
                val rec = state.getJSONObject("recognized")
                val h = rec.getJSONObject("h2h")
                for (fld in listOf("blueScore1", "blueScore2", "blueScore3", "blueAvg", "redScore1", "redScore2", "redScore3", "redAvg")) h.put(fld, JSONObject.NULL)
                h.put("bluePresAvg", 0.0); h.put("redPresAvg", 0.0); rec.put("winner", JSONObject.NULL)
            }
            "poomsae_reset_current" -> {
                val pm = payload.optString("mode", "recognized")
                val obj = state.getJSONObject(pm)
                val cur = obj.getJSONObject("current")
                val sett = obj.getJSONObject("settings")
                if (pm == "recognized") {
                    if (cur.optString("athleteName", "").isNotBlank()) {
                        val stack = obj.getJSONArray("previousStack")
                        stack.put(JSONObject(cur.toString()))
                        obj.put("previousStack", sliceArrayTail(stack, 60))
                    }
                    if (payload.optBoolean("nextAthlete", false) && obj.getJSONArray("queue").length() > 0) {
                        val q = obj.getJSONArray("queue")
                        val nxt = q.getJSONObject(0)
                        obj.put("queue", removeIdx(q, 0))
                        for (fld in listOf("athleteName", "club", "ageCategory", "weightCategory", "category", "poomsae1", "poomsae2", "poomsae3", "side")) {
                            if (nxt.has(fld) && !nxt.isNull(fld)) cur.put(fld, nxt.get(fld))
                        }
                    }
                    cur.put("round", 1); cur.put("poomsae", cur.optString("poomsae1"))
                    cur.put("timeLeft", sett.optInt("roundDuration", 90)); cur.put("restLeft", sett.optInt("restDuration", 30))
                    cur.put("round1Result", JSONObject.NULL); cur.put("round2Result", JSONObject.NULL); cur.put("round3Result", JSONObject.NULL)
                    cur.put("combinedAvg", JSONObject.NULL); cur.put("combinedPresAvg", JSONObject.NULL); cur.put("combinedRawAvg", JSONObject.NULL)
                    scheduleSave()
                } else {
                    cur.put("timerRunning", false)
                    cur.put("timer", if (sett.optString("timerDirection") == "reverse") sett.optInt("timeMax", 100) else 0)
                    cur.put("deductionLog", JSONArray())
                }
                cur.put("resetSeq", cur.optInt("resetSeq", 1) + 1); cur.put("phase", "idle"); cur.put("deductions", 0.0); cur.put("revealed", false)
                initPoomsaeJudges(pm); obj.put("winner", JSONObject.NULL)
            }
            "poomsae_queue_add" -> {
                val rec = state.getJSONObject("recognized")
                val curDef = rec.getJSONObject("current")
                payload.optJSONObject("item")?.let { it ->
                    rec.getJSONArray("queue").put(JSONObject().apply {
                        put("id", UUID.randomUUID().toString().take(8))
                        put("athleteName", it.optString("athleteName", "ATHLETE").trim().ifEmpty { "ATHLETE" })
                        put("club", it.optString("club", "").trim())
                        put("ageCategory", it.optString("ageCategory", curDef.optString("ageCategory", "Senior (18+)")))
                        put("weightCategory", it.optString("weightCategory", "").trim())
                        put("category", it.optString("category", "").trim())
                        put("poomsae1", it.optString("poomsae1", curDef.optString("poomsae1")))
                        put("poomsae2", it.optString("poomsae2", curDef.optString("poomsae2")))
                        put("poomsae3", it.optString("poomsae3", curDef.optString("poomsae3")))
                        put("side", it.optString("side", "blue"))
                    })
                    scheduleSave()
                }
            }
            "poomsae_queue_bulk_add" -> {
                val rec = state.getJSONObject("recognized")
                val curDef = rec.getJSONObject("current")
                val q = rec.getJSONArray("queue")
                val items = payload.optJSONArray("items") ?: JSONArray()
                var added = 0
                for (i in 0 until items.length()) {
                    val it = items.optJSONObject(i) ?: continue
                    val name = it.optString("athleteName", "").trim()
                    if (name.isEmpty()) continue
                    val age = it.optString("ageCategory", curDef.optString("ageCategory", "Senior (18+)")).trim()
                    val wt = it.optString("weightCategory", "").trim()
                    val cat = it.optString("category", if (wt.isNotEmpty()) "$age • $wt" else age).trim()
                    q.put(JSONObject().apply {
                        put("id", UUID.randomUUID().toString().take(8))
                        put("athleteName", name); put("club", it.optString("club", "").trim())
                        put("ageCategory", age); put("weightCategory", wt); put("category", cat)
                        put("poomsae1", it.optString("poomsae1", curDef.optString("poomsae1")).trim())
                        put("poomsae2", it.optString("poomsae2", curDef.optString("poomsae2")).trim())
                        put("poomsae3", it.optString("poomsae3", curDef.optString("poomsae3")).trim())
                        put("side", it.optString("side", "blue").trim().lowercase())
                    })
                    added++
                }
                scheduleSave(); broadcastLocked()
                return@synchronized JSONObject().apply { put("ok", true); put("added", added); put("totalQueue", q.length()) }
            }
            "poomsae_queue_load" -> {
                val rec = state.getJSONObject("recognized")
                val q = rec.getJSONArray("queue")
                val idx = payload.optInt("index", -1)
                if (idx in 0 until q.length()) {
                    val cur = rec.getJSONObject("current")
                    val sett = rec.getJSONObject("settings")
                    if (cur.optString("athleteName", "").isNotBlank()) {
                        val stack = rec.getJSONArray("previousStack")
                        stack.put(JSONObject(cur.toString()))
                        rec.put("previousStack", sliceArrayTail(stack, 60))
                    }
                    val nxt = q.getJSONObject(idx)
                    rec.put("queue", removeIdx(q, idx))
                    for (fld in listOf("athleteName", "club", "ageCategory", "weightCategory", "category", "poomsae1", "poomsae2", "poomsae3", "side")) {
                        if (nxt.has(fld) && !nxt.isNull(fld)) cur.put(fld, nxt.get(fld))
                    }
                    cur.put("round", 1); cur.put("poomsae", cur.optString("poomsae1")); cur.put("phase", "idle")
                    cur.put("timeLeft", sett.optInt("roundDuration", 90)); cur.put("restLeft", sett.optInt("restDuration", 30))
                    cur.put("deductions", 0.0); cur.put("revealed", false)
                    cur.put("round1Result", JSONObject.NULL); cur.put("round2Result", JSONObject.NULL); cur.put("round3Result", JSONObject.NULL)
                    cur.put("combinedAvg", JSONObject.NULL); cur.put("combinedPresAvg", JSONObject.NULL); cur.put("combinedRawAvg", JSONObject.NULL)
                    cur.put("resetSeq", cur.optInt("resetSeq", 1) + 1)
                    rec.put("winner", JSONObject.NULL); initPoomsaeJudges("recognized"); scheduleSave()
                }
            }
            "poomsae_queue_remove" -> {
                val rec = state.getJSONObject("recognized")
                val q = rec.getJSONArray("queue")
                val idx = payload.optInt("index", -1)
                if (idx in 0 until q.length()) { rec.put("queue", removeIdx(q, idx)); scheduleSave() }
            }
            "poomsae_queue_move" -> {
                val rec = state.getJSONObject("recognized")
                val q = rec.getJSONArray("queue")
                val idx = payload.optInt("index", -1)
                val nIdx = idx + payload.optInt("delta", 0)
                if (idx in 0 until q.length() && nIdx in 0 until q.length()) {
                    val tmp = q.get(idx); q.put(idx, q.get(nIdx)); q.put(nIdx, tmp); scheduleSave()
                }
            }
            "poomsae_queue_clear" -> { state.getJSONObject("recognized").put("queue", JSONArray()); scheduleSave() }
            "poomsae_declare_winner" -> {
                val pm = payload.optString("mode", "recognized")
                val obj = state.getJSONObject(pm)
                val ranks = obj.getJSONArray("rankings")
                val custom = payload.optJSONObject("winner")
                if (custom != null) {
                    custom.put("showOverlay", true); obj.put("winner", custom)
                } else if (ranks.length() > 0) {
                    val top = ranks.getJSONObject(0)
                    obj.put("winner", JSONObject().apply {
                        put("side", "gold"); put("name", top.optString("name")); put("club", top.optString("club"))
                        put("category", top.optString("category")); put("score", top.optDouble("total"))
                        put("podium", sliceArray(ranks, 4)); put("showOverlay", true)
                    })
                }
                emitSound("victory")
            }
            "poomsae_hide_winner" -> state.getJSONObject(payload.optString("mode", "recognized")).put("winner", JSONObject.NULL)
            "poomsae_delete_rank" -> {
                val pm = payload.optString("mode", "recognized")
                val rid = payload.optString("id")
                val old = state.getJSONObject(pm).getJSONArray("rankings")
                val next = JSONArray()
                for (i in 0 until old.length()) if (old.getJSONObject(i).optString("id") != rid) next.put(old.get(i))
                state.getJSONObject(pm).put("rankings", next); scheduleSave()
            }
            "poomsae_clear_ranks" -> {
                val pm = payload.optString("mode", "recognized")
                state.getJSONObject(pm).put("rankings", JSONArray())
                state.getJSONObject(pm).put("winner", JSONObject.NULL); scheduleSave()
            }
            "poomsae_judge_score" -> {
                val pm = payload.optString("mode", "recognized")
                val jid = payload.optString("judge", "J1")
                val sc = payload.optJSONObject("scores")
                if (pm in setOf("recognized", "freestyle") && sc != null) {
                    val judges = state.getJSONObject(pm).getJSONObject("current").getJSONObject("judges")
                    judges.optJSONObject(jid)?.let { jObj -> mergeObj(jObj, sc); recalcPoomsae(pm) }
                }
            }

            // ---- SCHEDULE / BREAK COUNTDOWN ----
            "schedule_start" -> {
                val sch = state.getJSONObject("schedule")
                val prKey = payload.optString("preset", "")
                val bp = BREAK_PRESETS[prKey]
                val dur: Int
                if (bp != null) {
                    sch.put("preset", prKey)
                    sch.put("title", payload.optString("title", "").ifEmpty { bp.title })
                    sch.put("subtitle", if (payload.has("subtitle")) payload.optString("subtitle") else bp.subtitle)
                    dur = payload.optInt("duration", bp.duration).let { if (it <= 0) bp.duration else it }
                } else {
                    sch.put("preset", "custom")
                    sch.put("title", payload.optString("title", "").ifEmpty { sch.optString("title", "BREAK") })
                    sch.put("subtitle", payload.optString("subtitle", ""))
                    dur = payload.optInt("duration", sch.optInt("duration", 300))
                }
                val finalDur = max(5, dur)
                sch.put("duration", finalDur); sch.put("timeLeft", finalDur)
                sch.put("showQr", payload.optBoolean("showQr", false))
                sch.put("paused", false); sch.put("active", true); emitSound("gong")
            }
            "schedule_pause" -> {
                val sch = state.getJSONObject("schedule")
                if (sch.optBoolean("active", false)) { sch.put("paused", !sch.optBoolean("paused", false)); emitSound("beep") }
            }
            "schedule_adjust" -> {
                val sch = state.getJSONObject("schedule")
                val nt = max(0, sch.optInt("timeLeft") + payload.optInt("delta", 0))
                sch.put("timeLeft", nt)
                if (nt > sch.optInt("duration")) sch.put("duration", nt)
            }
            "schedule_toggle_qr" -> {
                val sch = state.getJSONObject("schedule")
                sch.put("showQr", if (payload.has("showQr")) payload.optBoolean("showQr") else !sch.optBoolean("showQr", false))
            }
            "schedule_stop" -> {
                val sch = state.getJSONObject("schedule")
                sch.put("active", false); sch.put("paused", false); emitSound("beep")
            }
        }

        broadcastLocked()
        JSONObject().apply { put("ok", true) }
    }

    private fun removeIdx(arr: JSONArray, idx: Int): JSONArray {
        val out = JSONArray()
        for (i in 0 until arr.length()) if (i != idx) out.put(arr.get(i))
        return out
    }
}

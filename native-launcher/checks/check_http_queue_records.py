"""Exercise mixed queue persistence and finalization through the real codec/store."""
from pathlib import Path
import subprocess
import tempfile

from check_torr_completed_store import context, uri, source, journal, jsonjar
from kotlin_toolchain import JAVA, COMPILER, ROOT

checks = r'''package tv.orbit.shield
import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

private const val FILE = "https://example.invalid/record.bin?download=private-fixture"
private const val ACTIVE_ID = "00000000-0000-4000-8000-000000000002"
private const val DONE_ID = "00000000-0000-4000-8000-000000000003"
private const val RESTART_ID = "00000000-0000-4000-8000-000000000005"
private const val RESTART_DONE_ID = "00000000-0000-4000-8000-000000000006"
private const val SESSION_ID = "00000000-0000-4000-8000-000000000007"
private const val SESSION_FULL_ID = "00000000-0000-4000-8000-000000000008"
private const val SESSION_URL = "https://example.invalid/file?ticket=private-session-fixture"
private const val SESSION_COOKIE = "session=private-cookie-fixture"
private const val TREE = "content://provider/tree/downloads"
private val tag = "\"strong-private-fixture\""
private val legacyHash = "b".repeat(40)

fun main(args: Array<String>) {
    val ctx = Context(args[1])
    val origin = HttpDownloadOrigin(HttpDownloadUrl.parse(FILE), "a".repeat(64), tag)
    val pending = TorrDownloadJob(ACTIVE_ID, "", 0, 1024, "record.bin", TREE,
        "$TREE/document/partial", "record.bin", http = origin)
    val finalize = pending.copy(id = DONE_ID, document = "$TREE/document/other-partial", name = "done.bin", finalName = "done.bin",
        http = origin.copy(url = HttpDownloadUrl.parse("https://example.invalid/done.bin?download=finish-fixture"), resourceKey = "c".repeat(64)))
    val restart = pending.copy(id = RESTART_ID, document = "$TREE/document/restart-partial", name = "whole.bin", finalName = "whole.bin",
        http = origin.copy(resourceKey = "e".repeat(64), expectedEtag = null))
    val restartDone = restart.copy(id = RESTART_DONE_ID, document = "$TREE/document/whole-done", name = "whole-done.bin",
        finalName = "whole-done.bin", state = "done", offset = restart.total,
        http = restart.http!!.copy(url = null, resourceKey = "f".repeat(64)))
    val session = checkNotNull(HttpDownloadSession.create("https://example.invalid/", SESSION_URL, 1024, "application/octet-stream") { SESSION_COOKIE })
    val admitted = HttpDownloadAdmissionResult(session.url, session.url.resourceKey(), 1024, tag, session)
    val sessionJob = pending.copy(id = SESSION_ID, name = "site.bin", finalName = "site.bin", document = "$TREE/document/site",
        http = HttpDownloadOrigin(null, admitted.resourceKey, tag, sessionBound = true))
    val full = sessionJob.copy(id = SESSION_FULL_ID, name = "site-full.bin", finalName = "site-full.bin",
        tree = "content://provider/tree/archive", document = "content://provider/tree/archive/document/site")
    fun encode(job: TorrDownloadJob) = TorrDownloadJournalCodec.encode(job)
    fun row(id: String) = TorrDownloadStore.jobs.value.single { it.id == id }

    if (args[0] == "reload") {
        TorrDownloadStore.recover(ctx)
        val jobs = TorrDownloadStore.jobs.value
        check(jobs.size == 7 && jobs.first().hash == legacyHash && jobs.first().http == null &&
            jobs.first().backend == TorrBackend.EXTERNAL)
        check(row(ACTIVE_ID) == pending.copy(offset = 17, etag = tag, state = "paused"))
        check(row(DONE_ID) == finalize.copy(offset = 1024, etag = tag, state = "done", document = "$TREE/document/done", http = finalize.http!!.copy(url = null)))
        check(!encode(row(DONE_ID)).contains("finish-fixture") && !encode(row(DONE_ID)).contains("example.invalid"))
        check(runCatching { TorrDownloadStore.requireHttpAdmission(ctx, TREE, row(DONE_ID).http!!.resourceKey) }.exceptionOrNull() is HttpDownloadDuplicate)
        check(row(RESTART_ID) == restart.copy(offset = 31))
        check(row(RESTART_ID).requiresHttpRestart)
        check(row(RESTART_DONE_ID) == restartDone && !row(RESTART_DONE_ID).requiresHttpRestart)
        check(FILE !in encode(row(RESTART_DONE_ID)))
        check(row(SESSION_ID) == sessionJob.copy(offset = 123, etag = tag))
        check(TorrDownloadStore.sessionFor(SESSION_ID) == null)
        check(runCatching { TorrDownloadStore.queue(ctx, listOf(SESSION_ID)) }.exceptionOrNull() is HttpDownloadSessionRequired)
        check(row(SESSION_FULL_ID) == full.copy(offset = 1024, etag = tag))
        check(TorrDownloadStore.sessionFor(SESSION_FULL_ID) == null)
        TorrDownloadStore.queue(ctx, listOf(SESSION_FULL_ID)) // Finalization needs only the verified local partial.
        check(row(SESSION_FULL_ID).state == "queued")
        check(SESSION_URL !in ctx.journalFile.readText() && SESSION_COOKIE !in ctx.journalFile.readText())
        check(TorrDownloadStore.takeRecoveredQueue().isEmpty())
        println("PASS: cold mixed queue reopen and pause recovery; completed URL stays removed")
        return
    }

    val legacy = pending.copy(id = "00000000-0000-4000-8000-000000000001", hash = legacyHash, index = 3,
        document = "$TREE/document/torrent", name = "torrent.bin", finalName = "torrent.bin", http = null, grouped = true, parentId = "group")
    val waiting = legacy.copy(offset = 19, etag = tag, state = "queued", error = TORR_WAITING_SERVER)

    if (args[0].startsWith("network-")) {
        val interrupted = pending.copy(state = "running", offset = 7, etag = tag)
        val manual = legacy.copy(id = "00000000-0000-4000-8000-000000000021", index = 21,
            document = "$TREE/document/manual", finalName = "manual.bin")
        if (args[0] == "network-create") {
            check(!TorrDownloadResumeOptions.unmeteredOnly(ctx))
            check(!TorrDownloadResumeOptions.externalPowerOnly(ctx))
            TorrDownloadResumeOptions.write(ctx, true)
            if (args[2] == "power-only") TorrDownloadResumeOptions.writeExternalPowerOnly(ctx, true)
            else if (args[2] != "enable-later") TorrDownloadResumeOptions.writeUnmeteredOnly(ctx, true)
            listOf(interrupted, waiting, manual).forEach { TorrDownloadStore.add(ctx, it) }
            return
        }
        // A manual request can race the service's first journal recovery.
        TorrDownloadStore.queue(ctx, listOf(manual.id))
        TorrDownloadStore.recover(ctx)
        val held = setOf(interrupted.id, waiting.id)
        if (args[2] == "enable-later") {
            check(TorrDownloadStore.recoveryHold.value.jobIds.isEmpty())
            TorrDownloadResumeOptions.writeUnmeteredOnly(ctx, true)
            TorrDownloadStore.holdRecoveryForConditions()
        }
        val powerOnly = args[2] == "power-only"
        check(TorrDownloadResumeOptions.externalPowerOnly(ctx) == powerOnly && TorrDownloadResumeOptions.unmeteredOnly(ctx) != powerOnly)
        check(TorrDownloadStore.recoveryHold.value.jobIds == held)
        val reason = if (powerOnly) TorrDownloadRecoveryWait.EXTERNAL_POWER else TorrDownloadRecoveryWait.UNMETERED_NETWORK
        TorrDownloadStore.reportRecoveryWait(reason)
        check(!TorrDownloadStore.claimWorker(ctx, waiting.id) && !TorrDownloadStore.claimWorker(ctx, interrupted.id))
        check(TorrDownloadStore.claimWorker(ctx, manual.id))
        check(TorrDownloadStore.recoveryHold.value == TorrDownloadRecoveryHold(held, reason))

        // An explicit Resume releases just the selected row, while another interrupted transfer waits.
        TorrDownloadStore.queue(ctx, listOf(interrupted.id))
        check(TorrDownloadStore.claimWorker(ctx, interrupted.id))
        check(row(interrupted.id) == interrupted.copy(state = "queued"))
        check(TorrDownloadStore.recoveryHold.value == TorrDownloadRecoveryHold(setOf(waiting.id), reason))
        when (args[2]) {
            "pause" -> TorrDownloadStore.update(ctx, waiting.id) { it.asPaused() }
            "disable" -> TorrDownloadStore.pausePendingRecovery(ctx)
            else -> {
                check(TorrDownloadStore.takeRecoveredQueue() == listOf(waiting.id))
                check(row(waiting.id) == waiting && TorrDownloadStore.claimWorker(ctx, waiting.id))
            }
        }
        if (args[2] in setOf("pause", "disable")) check(row(waiting.id) == waiting.asPaused())
        check(TorrDownloadStore.recoveryHold.value == TorrDownloadRecoveryHold() && TorrDownloadStore.takeRecoveredQueue().isEmpty())
        println("PASS: conditional recovery holds only recovered IDs and preserves exact rows on ${args[2]}")
        return
    }

    if (args[0].startsWith("waiting-")) {
        val resumeInterrupted = args[2] == "retry-off"
        val ordinary = pending.copy(state = "running", offset = 7, etag = tag, error = "retrying")
        if (args[0] == "waiting-create") {
            TorrDownloadResumeOptions.write(ctx, resumeInterrupted)
            TorrDownloadRetryOptions.write(ctx, !resumeInterrupted)
            TorrDownloadStore.add(ctx, waiting)
            TorrDownloadStore.add(ctx, ordinary)
            return
        }
        TorrDownloadStore.recover(ctx)
        check(row(waiting.id) == waiting.copy(state = "paused", error = ""))
        val recovered = TorrDownloadStore.takeRecoveredQueue()
        if (resumeInterrupted) {
            check(row(ordinary.id) == ordinary.copy(state = "queued", error = ""))
            check(recovered == listOf(ordinary.id))
        } else {
            check(row(ordinary.id) == ordinary.copy(state = "paused"))
            check(recovered.isEmpty())
        }
        println("PASS: cold TorrServer wait pauses when ${args[2]} and preserves checkpoint and ordinary recovery")
        return
    }

    if (args[0].startsWith("resume-")) {
        fun torrent(suffix: String) = legacy.copy(id = "00000000-0000-4000-8000-0000000000$suffix", index = suffix.toInt(),
            name = "$suffix.bin", finalName = "$suffix.bin", document = "$TREE/document/$suffix")
        val interruptedHttp = pending.copy(offset = 5, etag = tag, state = "running", error = "retrying")
        val interruptedTorrent = legacy.copy(offset = 7, etag = tag, state = "queued")
        val manuallyPaused = torrent("09").copy(offset = 3, etag = tag)
        val failed = torrent("10").copy(state = "error", error = "storage")
        val prefetch = torrent("11").copy(state = "queued", prefetchMovieId = "movie:one", error = TORR_WAITING_SERVER)
        val noValidator = torrent("12").copy(offset = 1, state = "running", error = TORR_WAITING_SERVER)
        val bundled = torrent("13").copy(offset = 31, etag = tag, state = "running", backend = TorrBackend.BUNDLED)
        val parked = torrent("14").copy(offset = waiting.offset, etag = tag, state = waiting.state, error = waiting.error)
        fun selected(suffix: String) = torrent(suffix).copy(prefetchMovieId = "movie:one", pinned = true)
        val selectedQueued = selected("15").copy(state = "queued")
        val selectedActive = selected("16").copy(state = "running", offset = 31, etag = tag, backend = TorrBackend.BUNDLED)
        val selectedPaused = selected("17").copy(offset = 21, etag = tag)
        val selectedWeak = selected("18").copy(state = "running", offset = 31, etag = "W/" + tag)
        val autoActive = torrent("19").copy(prefetchMovieId = "movie:one", state = "running", offset = 31, etag = tag)
        val finalizing = finalize.copy(state = "finalizing", offset = finalize.total, etag = tag)
        if (args[0] == "resume-create") {
            check(!TorrDownloadResumeOptions.read(ctx))
            TorrDownloadResumeOptions.write(ctx, true)
            listOf(interruptedHttp, interruptedTorrent, manuallyPaused, failed, prefetch, noValidator, bundled, parked, finalizing,
                selectedQueued.copy(pinned = false), selectedActive.copy(pinned = false), selectedPaused, selectedWeak, autoActive,
                restart.copy(state = "running")).forEach { TorrDownloadStore.add(ctx, it) }
            val card = selectedActive.prefetchMovieId
            val queued = row(selectedQueued.id)
            val active = row(selectedActive.id)
            check(TorrDownloadStore.pinEpisode(ctx, active, "movie:other") == null)
            check(TorrDownloadStore.pinEpisode(ctx, manuallyPaused, "") == null)
            check(TorrDownloadStore.pinEpisode(ctx, interruptedHttp, card) == null)
            for (stale in listOf(active.copy(tree = "other"), active.copy(document = "other"),
                active.copy(backend = TorrBackend.EXTERNAL), active.copy(total = 1), active.copy(index = 1))) {
                check(TorrDownloadStore.pinEpisode(ctx, stale, card) == null)
            }
            val before = ctx.journalFile.readText()
            ctx.failWriteOnce = true
            check(runCatching { TorrDownloadStore.pinEpisode(ctx, active, card) }.isFailure)
            check(row(active.id) == active && ctx.journalFile.readText() == before)
            check(TorrDownloadStore.pinEpisode(ctx, queued, card) == selectedQueued)
            // The worker claimed the row and committed a checkpoint while the card was open.
            val snapshot = active.copy(state = "queued", offset = 0, etag = null)
            check(TorrDownloadStore.pinEpisode(ctx, snapshot, card) == selectedActive)
            check(TorrDownloadStore.pinEpisode(ctx, snapshot, card) == selectedActive)
            check(runCatching { TorrDownloadStore.update(ctx, active.id) { it.copy(pinned = false) } }.isFailure)
            check(TorrDownloadStore.pinEpisode(ctx, selectedPaused.copy(state = "running"), card) == null)
            check(TorrDownloadStore.beginDiscard(ctx, selectedPaused.id) == selectedPaused)
            check(TorrDownloadStore.pinEpisode(ctx, selectedPaused, card) == null)
            TorrDownloadStore.endDiscard(selectedPaused.id)
            val renaming = selected("20").copy(state = "finalizing", pinned = false, offset = legacy.total, etag = tag)
            TorrDownloadStore.add(ctx, renaming)
            check(TorrDownloadStore.pinEpisode(ctx, renaming, card) == renaming && row(renaming.id) == renaming)
            val done = TorrDownloadStore.update(ctx, renaming.id) { it.copy(state = "done") }
            check(TorrDownloadStore.pinEpisode(ctx, done, card) == done.copy(pinned = true))
            println("PASS: promoting an episode preserves its checkpoint, commit, identity, rename and pause boundaries")
            TorrDownloadStore.add(ctx, sessionJob, admitted)
            TorrDownloadStore.queue(ctx, listOf(SESSION_ID))
            check(TorrDownloadStore.takeRecoveredQueue().isEmpty())
            return
        }
        TorrDownloadStore.recover(ctx)
        check(row(ACTIVE_ID) == interruptedHttp.copy(state = "queued", error = ""))
        check(row(legacy.id) == interruptedTorrent)
        check(row(manuallyPaused.id) == manuallyPaused && row(failed.id) == failed)
        check(row(prefetch.id) == prefetch.copy(state = "paused", error = ""))
        check(row(noValidator.id) == noValidator.copy(state = "paused", error = ""))
        check(row(bundled.id) == bundled.copy(state = "queued"))
        check(row(parked.id) == parked)
        check(row(selectedQueued.id) == selectedQueued)
        check(row(selectedActive.id) == selectedActive.copy(state = "queued"))
        check(row(selectedPaused.id) == selectedPaused)
        check(row(selectedWeak.id) == selectedWeak.copy(state = "paused"))
        check(row(autoActive.id) == autoActive.copy(state = "paused"))
        check(row(finalizing.id) == finalizing.copy(state = "error", error = "finalizing"))
        check(row(RESTART_ID) == restart && row(SESSION_ID) == sessionJob)
        check(TorrDownloadStore.claimWorker(ctx, legacy.id))
        val recoveredIds = TorrDownloadStore.takeRecoveredQueue()
        check(recoveredIds == listOf(ACTIVE_ID, bundled.id, parked.id, selectedQueued.id, selectedActive.id))
        TorrDownloadStore.pauseRecovered(ctx, recoveredIds + legacy.id)
        check(row(ACTIVE_ID) == interruptedHttp.copy(state = "paused", error = ""))
        check(row(legacy.id) == interruptedTorrent)
        check(row(bundled.id) == bundled.copy(state = "paused"))
        check(row(parked.id) == parked.copy(state = "paused", error = ""))
        TorrDownloadStore.recover(ctx)
        check(TorrDownloadStore.takeRecoveredQueue().isEmpty())
        TorrDownloadStore.update(ctx, parked.id) { parked }
        TorrDownloadStore.update(ctx, ACTIVE_ID) { interruptedHttp }
        TorrDownloadStore.pauseAll(ctx)
        check(row(parked.id) == parked.copy(state = "paused", error = ""))
        check(row(ACTIVE_ID) == interruptedHttp.copy(state = "paused"))
        println("PASS: opt-in cold recovery queues resumable work once, preserves checkpoints and excludes manual pauses, errors, unsafe or claimed work")
        return
    }

    val legacyWire = JSONObject(encode(legacy))
    check(legacyWire.getString("hash") == legacyHash && legacyWire.getInt("index") == 3 &&
        !legacyWire.has("http") && !legacyWire.has("torrent"))
    check(TorrDownloadJournalCodec.readLegacy(JSONArray().put(legacyWire).toString(), "[]") == listOf(legacy))
    val bundled = legacy.copy(backend = TorrBackend.BUNDLED)
    val bundledWire = JSONObject(encode(bundled))
    check(!bundledWire.has("hash") && !bundledWire.has("index"))
    check(bundledWire.getJSONObject("torrent").getString("backend") == "bundled")
    check(TorrDownloadJournalCodec.decode(bundledWire.toString()) == bundled)
    check(runCatching { TorrDownloadJournalCodec.readLegacy(JSONArray().put(bundledWire).toString(), "[]") }.isFailure)
    fun rejectsBundled(change: JSONObject.() -> Unit) {
        check(runCatching { TorrDownloadJournalCodec.decode(JSONObject(bundledWire.toString()).apply(change).toString()) }.isFailure)
    }
    rejectsBundled { put("hash", legacyHash) }
    rejectsBundled { put("torrent", JSONObject.NULL) }
    rejectsBundled { getJSONObject("torrent").put("backend", "unknown") }
    rejectsBundled { getJSONObject("torrent").put("backend", "external") }
    rejectsBundled { getJSONObject("torrent").remove("backend") }
    rejectsBundled { getJSONObject("torrent").put("index", "3") }

    val httpWire = JSONObject(encode(pending))
    check(!httpWire.has("hash") && !httpWire.has("index") && !httpWire.has("torrent"))
    check(httpWire.getJSONObject("http").let { it.getString("url") == FILE && it.getString("expectedEtag") == tag && !it.has("restartOnly") })
    check(TorrDownloadJournalCodec.decode(httpWire.toString()) == pending)
    check("private-fixture" !in pending.toString() && "private-fixture" !in pending.copy(etag = tag).toString())
    for (value in listOf(JSONArray().put(httpWire).toString(), JSONArray().put(legacyWire).put(httpWire).toString())) {
        check(runCatching { TorrDownloadJournalCodec.readLegacy(value, null) }.isFailure)
        check(runCatching { TorrDownloadJournalCodec.readLegacy("[]", value) }.isFailure)
    }
    fun rejects(base: JSONObject = httpWire, change: JSONObject.() -> Unit) {
        val malformed = JSONObject(base.toString()).apply(change)
        val error = runCatching { TorrDownloadJournalCodec.decode(malformed.toString()) }.exceptionOrNull()
        check(error is IllegalArgumentException && error.cause == null && "private-fixture" !in error.toString())
    }
    rejects { put("hash", "") }
    rejects { put("index", 0) }
    rejects { put("torrent", bundledWire.getJSONObject("torrent")) }
    check(runCatching { TorrDownloadJournalCodec.validate(listOf(pending.copy(backend = TorrBackend.BUNDLED))) }.isFailure)
    rejects { put("http", JSONObject.NULL) }
    rejects { put("http", FILE) }
    rejects { put("unexpected", FILE) }
    rejects { getJSONObject("http").put("resourceKey", "not-a-key") }
    rejects { getJSONObject("http").put("expectedEtag", "W/$tag") }
    rejects { getJSONObject("http").put("url", "https://test:private-fixture@example.invalid/file") }
    rejects { getJSONObject("http").remove("url") }
    rejects { getJSONObject("http").put("url", JSONObject.NULL) }
    rejects { put("offset", 17) }
    rejects { put("offset", 17); put("etag", "\"changed\"") }
    rejects { put("offset", 0); put("etag", "\"changed\"") }
    rejects { put("total", 0) }
    rejects { put("total", "1024") }
    rejects { put("offset", 0.5) }
    rejects { put("grouped", true); put("parentId", "group") }
    rejects { put("prefetchMovieId", "movie:test") }
    rejects { put("state", "finalizing") }
    rejects { put("state", "done"); put("offset", 1024); put("etag", tag) }
    check(TorrDownloadJournalCodec.decode(encode(pending.copy(etag = tag))) == pending.copy(etag = tag))

    val restartWire = JSONObject(encode(restart.copy(offset = 31)))
    val restartOriginWire = restartWire.getJSONObject("http")
    check(restartOriginWire.opt("restartOnly") == true && !restartOriginWire.has("expectedEtag"))
    check(!restartWire.has("hash") && !restartWire.has("index") && restartWire.isNull("etag"))
    check(TorrDownloadJournalCodec.decode(restartWire.toString()) == restart.copy(offset = 31))
    check(runCatching { TorrDownloadJournalCodec.readLegacy("[${restartWire}]", null) }.isFailure)
    rejects(restartWire) { getJSONObject("http").put("expectedEtag", tag) }
    rejects(restartWire) { getJSONObject("http").put("expectedEtag", JSONObject.NULL) }
    rejects(restartWire) { getJSONObject("http").put("restartOnly", false) }
    rejects(restartWire) { getJSONObject("http").put("restartOnly", "true") }
    rejects(restartWire) { getJSONObject("http").put("restartOnly", JSONObject.NULL) }
    rejects(restartWire) { getJSONObject("http").remove("restartOnly") }
    rejects(restartWire) { put("etag", tag) }
    rejects(restartWire) { put("offset", -1) }
    rejects(restartWire) { put("offset", 1025) }
    rejects(restartWire) { put("state", "finalizing") }
    rejects(restartWire) { put("state", "done"); put("offset", 1024) }
    check(TorrDownloadJournalCodec.decode(encode(restartDone)) == restartDone)

    check(ctx.prefs.edit().putString("downloads.folder", "unchanged").commit())
    TorrDownloadStore.add(ctx, legacy)
    TorrDownloadStore.requireHttpAdmission(ctx, TREE, origin.resourceKey)
    TorrDownloadStore.add(ctx, pending)
    check(!TorrDownloadStore.beginTorrentRemoval(ctx, legacyHash))
    val otherHash = "d".repeat(40)
    check(TorrDownloadStore.beginTorrentRemoval(ctx, otherHash))
    check(runCatching { TorrDownloadStore.requireHttpAdmission(ctx, TREE, origin.resourceKey) }.exceptionOrNull() is HttpDownloadDuplicate)
    val duplicate = pending.copy(id = "00000000-0000-4000-8000-000000000004", document = "$TREE/document/different", finalName = "other.bin",
        http = origin.copy(url = HttpDownloadUrl.parse("https://example.invalid/alternate-redirect")))
    check(runCatching { TorrDownloadStore.add(ctx, duplicate) }.exceptionOrNull() is HttpDownloadDuplicate)
    val otherTree = "content://provider/tree/other"
    TorrDownloadStore.requireHttpAdmission(ctx, otherTree, origin.resourceKey)
    TorrDownloadStore.add(ctx, duplicate.copy(tree = otherTree, document = "$otherTree/document/partial"))
    TorrDownloadStore.removeRecord(ctx, duplicate.id)
    val local = duplicate.copy(tree = LOCAL_DOWNLOAD_TREE, document = "$LOCAL_DOWNLOAD_TREE/document/download",
        offset = duplicate.total, etag = tag, state = "done", http = origin.copy(url = null))
    TorrDownloadStore.add(ctx, local)
    check(runCatching { TorrDownloadStore.removeRecord(ctx, local.id) }.isFailure)
    check(TorrDownloadStore.beginDeleteCompleted(ctx, local) == local)
    TorrDownloadStore.finishDeleteCompleted(ctx, local)
    TorrDownloadStore.endDiscard(local.id)
    check(TorrDownloadStore.jobs.value.none { it.id == local.id })
    println("PASS: local HTTP download can be deleted but not forgotten")
    TorrDownloadStore.add(ctx, finalize)
    TorrDownloadStore.queue(ctx, listOf(pending.id, finalize.id))
    check(TorrDownloadStore.claimWorker(ctx, pending.id))
    TorrDownloadStore.update(ctx, pending.id) { it.copy(state = "running", offset = 17, etag = tag) }
    check(runCatching { TorrDownloadStore.resetHttpCheckpoint(ctx, pending.id) }.isFailure)
    TorrDownloadStore.releaseWorker(pending.id)
    for (change in listOf<(TorrDownloadJob) -> TorrDownloadJob>(
        { it.copy(http = origin.copy(url = HttpDownloadUrl.parse("https://example.invalid/wrong"))) },
        { it.copy(http = origin.copy(resourceKey = "e".repeat(64))) },
        { it.copy(http = origin.copy(expectedEtag = "\"changed\""), etag = "\"changed\"") },
        { it.copy(document = "$TREE/document/not-owned") },
        { it.copy(offset = 16) },
        { it.copy(http = origin.copy(url = null), state = "done", offset = 1024) },
    )) {
        check(runCatching { TorrDownloadStore.update(ctx, pending.id, change) }.isFailure)
    }
    TorrDownloadStore.update(ctx, finalize.id) { it.copy(state = "finalizing", offset = it.total, etag = tag) }
    val beforeDone = ctx.journalFile.readText()
    check("finish-fixture" in beforeDone)
    fun accept(j: TorrDownloadJob) = j.copy(state = "done", document = "$TREE/document/done", http = j.http!!.copy(url = null))
    ctx.failWriteOnce = true
    check(runCatching { TorrDownloadStore.update(ctx, finalize.id, ::accept) }.isFailure)
    check(ctx.journalFile.readText() == beforeDone && row(finalize.id).http!!.url != null)
    TorrDownloadStore.update(ctx, finalize.id, ::accept)
    check(row(finalize.id).http!!.url == null && "finish-fixture" !in ctx.journalFile.readText())
    check("private-fixture" in ctx.journalFile.readText()) // Unfinished direct source is still resumable.
    check(runCatching { TorrDownloadStore.update(ctx, finalize.id) { it.copy(state = "paused", http = finalize.http) } }.isFailure)
    TorrDownloadStore.add(ctx, restart)
    check(!row(RESTART_ID).requiresHttpRestart)
    check(runCatching { TorrDownloadStore.queue(ctx, listOf(RESTART_ID), restartId = RESTART_ID) }.isFailure)
    TorrDownloadStore.queue(ctx, listOf(RESTART_ID))
    check(TorrDownloadStore.claimWorker(ctx, RESTART_ID))
    TorrDownloadStore.update(ctx, RESTART_ID) { it.copy(state = "running") }
    TorrDownloadStore.update(ctx, RESTART_ID) { it.copy(state = "paused") }
    check(runCatching { TorrDownloadStore.queue(ctx, listOf(RESTART_ID)) }.isFailure) // Tail flush can turn zero into a partial.
    TorrDownloadStore.update(ctx, RESTART_ID) { it.copy(offset = 64) }
    check(runCatching { TorrDownloadStore.resetHttpCheckpoint(ctx, RESTART_ID) }.isFailure) // Pause wins the reset race.
    TorrDownloadStore.releaseWorker(RESTART_ID)
    val beforeQueue = ctx.journalFile.readText()
    for (reject in listOf<() -> Unit>(
        { TorrDownloadStore.queue(ctx, listOf(RESTART_ID)) },
        { TorrDownloadStore.queue(ctx, listOf(RESTART_ID, legacy.id)) },
        { TorrDownloadStore.queue(ctx, listOf(RESTART_ID, legacy.id), restartId = RESTART_ID) },
        { TorrDownloadStore.queue(ctx, listOf(RESTART_ID), restartId = legacy.id) },
        { TorrDownloadStore.queue(ctx, listOf(legacy.id), restartId = legacy.id) },
    )) check(runCatching(reject).isFailure && ctx.journalFile.readText() == beforeQueue)
    TorrDownloadStore.queue(ctx, listOf(RESTART_ID), restartId = RESTART_ID)
    check(row(RESTART_ID) == restart.copy(offset = 64, state = "queued")) // Approval alone is not a reset.
    check(runCatching { TorrDownloadStore.resetHttpCheckpoint(ctx, RESTART_ID) }.isFailure)
    TorrDownloadStore.update(ctx, RESTART_ID) { it.copy(state = "running") }
    check(runCatching { TorrDownloadStore.resetHttpCheckpoint(ctx, RESTART_ID) }.isFailure) // No worker owns it.
    TorrDownloadStore.update(ctx, RESTART_ID) { it.copy(state = "paused") }
    TorrDownloadStore.queue(ctx, listOf(RESTART_ID), restartId = RESTART_ID)
    check(TorrDownloadStore.claimWorker(ctx, RESTART_ID))
    TorrDownloadStore.update(ctx, RESTART_ID) { it.copy(state = "running") }
    val old = row(RESTART_ID)
    val beforeReset = ctx.journalFile.readText()
    check(runCatching { TorrDownloadStore.update(ctx, RESTART_ID) { it.copy(offset = 0) } }.isFailure)
    ctx.failWriteOnce = true
    check(runCatching { TorrDownloadStore.resetHttpCheckpoint(ctx, RESTART_ID) }.isFailure)
    check(row(RESTART_ID) == old && ctx.journalFile.readText() == beforeReset)
    check(TorrDownloadStore.resetHttpCheckpoint(ctx, RESTART_ID) == old.copy(offset = 0))
    check(row(RESTART_ID) == old.copy(offset = 0) && ctx.journalFile.readText() != beforeReset)
    TorrDownloadStore.update(ctx, RESTART_ID) { it.copy(offset = 31) }
    TorrDownloadStore.releaseWorker(RESTART_ID)

    check(runCatching { TorrDownloadStore.add(ctx, restartDone) }.isFailure)
    val ready = restartDone.copy(offset = 0, state = "paused", document = "$TREE/document/whole-done-partial",
        http = restartDone.http!!.copy(url = restart.http!!.url))
    TorrDownloadStore.add(ctx, ready)
    check(runCatching { TorrDownloadStore.update(ctx, RESTART_DONE_ID) { restartDone } }.isFailure)
    TorrDownloadStore.queue(ctx, listOf(RESTART_DONE_ID))
    check(TorrDownloadStore.claimWorker(ctx, RESTART_DONE_ID))
    TorrDownloadStore.update(ctx, RESTART_DONE_ID) { it.copy(offset = it.total, state = "running") }
    check(!row(RESTART_DONE_ID).requiresHttpRestart && runCatching { TorrDownloadStore.resetHttpCheckpoint(ctx, RESTART_DONE_ID) }.isFailure)
    TorrDownloadStore.update(ctx, RESTART_DONE_ID) { it.copy(state = "finalizing") }
    check(TorrDownloadStore.update(ctx, RESTART_DONE_ID) { restartDone } == restartDone)
    TorrDownloadStore.releaseWorker(RESTART_DONE_ID)
    val sessionWire = JSONObject(encode(sessionJob))
    check(sessionWire.getJSONObject("http").let { it.opt("sessionBound") == true && !it.has("url") && it.opt("expectedEtag") == tag })
    check(TorrDownloadJournalCodec.decode(sessionWire.toString()) == sessionJob)
    for (marker in listOf(false, "true", JSONObject.NULL)) rejects(sessionWire) { getJSONObject("http").put("sessionBound", marker) }
    rejects(sessionWire) { getJSONObject("http").put("url", SESSION_URL) }
    rejects(sessionWire) { getJSONObject("http").put("url", JSONObject.NULL) }
    rejects(sessionWire) { getJSONObject("http").remove("expectedEtag"); getJSONObject("http").put("restartOnly", true) }
    rejects(sessionWire) { getJSONObject("http").remove("sessionBound") }

    check(runCatching { TorrDownloadStore.add(ctx, sessionJob) }.exceptionOrNull() is HttpDownloadSessionRequired)
    ctx.failWriteOnce = true
    check(runCatching { TorrDownloadStore.add(ctx, sessionJob, admitted) }.isFailure)
    check(TorrDownloadStore.sessionFor(SESSION_ID) == null && TorrDownloadStore.jobs.value.none { it.id == SESSION_ID })
    TorrDownloadStore.add(ctx, sessionJob, admitted)
    check(TorrDownloadStore.sessionFor(SESSION_ID) === session)
    TorrDownloadStore.queue(ctx, listOf(SESSION_ID))
    check(TorrDownloadStore.claimWorker(ctx, SESSION_ID))
    TorrDownloadStore.update(ctx, SESSION_ID) { it.copy(state = "paused", offset = 123, etag = tag) }
    check(runCatching { TorrDownloadStore.bindSession(ctx, SESSION_ID, admitted) }.isFailure)
    TorrDownloadStore.releaseWorker(SESSION_ID)
    TorrDownloadStore.invalidateSession(SESSION_ID)
    check(runCatching { TorrDownloadStore.queue(ctx, listOf(SESSION_ID, legacy.id)) }.exceptionOrNull() is HttpDownloadSessionRequired)
    check(row(legacy.id).state == "paused")
    for (other in listOf(admitted.copy(size = 1025), admitted.copy(strongEtag = "\"changed\""), admitted.copy(resourceKey = "1".repeat(64)), admitted.copy(session = null))) {
        check(runCatching { TorrDownloadStore.bindSession(ctx, SESSION_ID, other) }.isFailure)
    }
    val diskBeforeBind = ctx.journalFile.readText()
    TorrDownloadStore.bindSession(ctx, SESSION_ID, admitted)
    check(TorrDownloadStore.sessionFor(SESSION_ID) === session && ctx.journalFile.readText() == diskBeforeBind)
    TorrDownloadStore.queue(ctx, listOf(SESSION_ID))

    TorrDownloadStore.add(ctx, full, admitted)
    TorrDownloadStore.update(ctx, SESSION_FULL_ID) { it.copy(offset = it.total, etag = tag) }
    check(TorrDownloadStore.sessionFor(SESSION_FULL_ID) == null)
    val saved = ctx.journalFile.readText()
    check("private-session-fixture" !in saved && "private-cookie-fixture" !in saved)
    check(ctx.prefs.getString("downloads.folder", null) == "unchanged")
    println("PASS: typed encoding, malformed/legacy rejection, immutable checkpoints, durable restart, URL removal and volatile session binding")
}
'''

base = ROOT / 'native-launcher/app/src/main/java/tv/orbit/shield'
production = [base / name for name in ('LocalDownloadTree.kt', 'TorrDownloadStore.kt', 'TorrDownloadResumeOptions.kt', 'TorrDownloadRetryOptions.kt',
                                       'TorrDownloadJournal.kt', 'TorrDownloadJournalCodec.kt', 'HttpDownloadAdmission.kt')]
cp = ':'.join(map(str, [COMPILER[1], COMPILER[4], jsonjar]))
with tempfile.TemporaryDirectory(prefix='gostex-http-queue-') as td:
    folder = Path(td)
    for name, body in [('Context.kt', context), ('Uri.kt', uri), ('Source.kt', source), ('Journal.kt', journal), ('Checks.kt', checks)]:
        (folder / name).write_text(body)
    compile_cmd = [str(JAVA), '-cp', ':'.join(map(str, COMPILER)), 'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
                   '-no-stdlib', '-no-reflect', '-classpath', cp, '-d', str(folder / 'classes'),
                   *map(str, production), *map(str, folder.glob('*.kt'))]
    result = subprocess.run(compile_cmd, capture_output=True, text=True, timeout=60)
    if result.returncode:
        raise SystemExit(result.stderr)
    cases = [('queue', 'create'), ('queue', 'reload'), ('resume', 'resume-create'), ('resume', 'resume-reload')]
    cases += [(option, phase) for option in ('retry-off', 'resume-off') for phase in ('waiting-create', 'waiting-reload')]
    cases += [(option, phase) for option in ('allow', 'pause', 'disable', 'enable-later', 'power-only') for phase in ('network-create', 'network-reload')]
    for prefs_name, phase in cases:
        prefs = folder / (prefs_name + '.properties')
        result = subprocess.run([str(JAVA), '-cp', f'{folder / "classes"}:{cp}', 'tv.orbit.shield.ChecksKt', phase,
                                 str(prefs), prefs_name], capture_output=True, text=True, timeout=15)
        print(result.stdout, end='')
        if result.returncode:
            raise SystemExit(result.stderr)

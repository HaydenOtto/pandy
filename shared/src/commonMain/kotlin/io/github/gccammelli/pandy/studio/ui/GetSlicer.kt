// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.ui

import io.github.gccammelli.pandy.ui.*

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.gccammelli.pandy.ApiException
import io.github.gccammelli.pandy.LocalPlatform
import io.github.gccammelli.pandy.failureText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/** Where the slicer plugin is published. */
const val PLUGIN_RELEASE = "https://api.github.com/repos/gccammelli/pandy-slicer-plugin/releases/latest"
const val PLUGIN_ASSET = "pandy-slicer-plugin.apk"
/** Larger than any plugin build; a download past this is not the plugin. */
const val PLUGIN_MAX_BYTES = 400_000_000L

/** The plugin file of a release: where to download it, and what it must be. */
data class PluginDownload(val url: String, val sha256: String, val size: Long, val version: String)

/**
 * Reads GitHub's description of a release. The plugin is only installed when the release states the file's SHA-256
 * (GitHub records it at upload), and, unless [anyHost] (debug builds testing a local copy), when it comes from GitHub.
 */
fun pluginDownload(releaseJson: String, anyHost: Boolean = false): PluginDownload {
    val release = runCatching { Json.parseToJsonElement(releaseJson).jsonObject }.getOrNull() ?: throw ApiException("The slicer's release could not be read.")
    val asset = runCatching { release["assets"]!!.jsonArray.map { it.jsonObject }.first { it["name"]?.jsonPrimitive?.contentOrNull == PLUGIN_ASSET } }.getOrNull()
        ?: throw ApiException("The slicer isn't published yet.")
    val url = asset["browser_download_url"]?.jsonPrimitive?.contentOrNull.orEmpty()
    val sha = asset["digest"]?.jsonPrimitive?.contentOrNull.orEmpty().removePrefix("sha256:").lowercase()
    val size = asset["size"]?.jsonPrimitive?.longOrNull ?: 0L
    if (!Regex("[0-9a-f]{64}").matches(sha)) throw ApiException("The slicer's release has no checksum; not installing it.")
    if (size !in 1..PLUGIN_MAX_BYTES) throw ApiException("The slicer's release has an unexpected size; not installing it.")
    if (!anyHost && !url.startsWith("https://github.com/gccammelli/pandy-slicer-plugin/releases/download/")) throw ApiException("The slicer's release points outside GitHub; not installing it.")
    return PluginDownload(url, sha, size, release["tag_name"]?.jsonPrimitive?.contentOrNull.orEmpty())
}

/**
 * Whether release [latest] ("v0.1.5") is newer than the installed plugin [installed] ("0.1.4"). Versions are compared
 * number by number; anything that isn't a plain dotted version is never offered as an update.
 */
fun pluginUpdateAvailable(installed: String?, latest: String): Boolean {
    fun parts(v: String?) = v?.trim()?.removePrefix("v")?.split('.')?.map { it.toIntOrNull() ?: return null }
    val have = parts(installed) ?: return false
    val next = parts(latest) ?: return false
    for (i in 0 until maxOf(have.size, next.size)) {
        val a = have.getOrElse(i) { 0 }; val b = next.getOrElse(i) { 0 }
        if (a != b) return b > a
    }
    return false
}

/**
 * Looks for a newer slicer plugin once per Pandy session, when Studio opens: [StudioSession.pluginUpdate] is then the
 * newer release, or stays null (none, not installed, offline, unreadable release: nothing is offered).
 */
suspend fun checkPluginUpdate(ui: io.github.gccammelli.pandy.PlatformUi) {
    if (StudioSession.pluginChecked) return
    val installed = ui.slicerPluginVersion() ?: return
    // Counted once it has an answer: leaving Studio mid-read leaves it for the next time Studio opens.
    val latest = try { ui.latestSlicerPlugin() } catch (e: CancellationException) { throw e } catch (_: Throwable) { null }
    StudioSession.pluginChecked = true
    // What is installed now: an update may have gone in while the release was read.
    if (latest != null && pluginUpdateAvailable(ui.slicerPluginVersion() ?: installed, latest.version)) StudioSession.pluginUpdate = latest
}

/** The update's own disclosure: the same download as the first install ([SLICER_CONSENT]). */
const val UPDATE_CHECKS = "It is downloaded from GitHub, not your app store, and checked like the first install."

/** How long the update card watches for Android to finish installing it. */
const val INSTALL_WATCH_SECONDS = 300

const val NO_NEWER_SLICER = "No newer slicer is published yet. Try again later."

/** "You have 0.1.4; 0.1.5 is available." (what is known of the two). */
fun pluginVersions(installed: String?, latest: String?): String = listOfNotNull(
    installed?.takeIf { it.isNotBlank() }?.let { "You have $it" }, latest?.removePrefix("v")?.takeIf { it.isNotBlank() }?.let { "$it is available" },
).joinToString("; ").ifEmpty { "Pandy installs the newest slicer published on GitHub" } + "."

/**
 * An update handed to Android's installer ([StudioSession.pluginInstalling]) that is now installed: the offer goes,
 * without reading the release again. True when it did.
 */
fun reconcilePluginUpdate(ui: io.github.gccammelli.pandy.PlatformUi): Boolean {
    val target = StudioSession.pluginInstalling ?: return false
    val have = ui.slicerPluginVersion() ?: return false // not installed, or it can't say: not done yet
    if (pluginUpdateAvailable(have, target)) return false
    StudioSession.pluginInstalling = null; StudioSession.pluginUpdate = null
    // The failed slice it was for, wherever the update was started; a slice running or done is left alone.
    StudioSession.studio?.let { s -> if ((s.state as? io.github.gccammelli.pandy.studio.studio.SliceState.Failed)?.pluginUpdate == true)
        s.state = io.github.gccammelli.pandy.studio.studio.SliceState.Idle }
    return true
}

/**
 * Updates the installed slicer plugin through the same checked download as the first install (the release's SHA-256,
 * Pandy's signature). [why]: what the update fixes, when a slice needed it.
 */
@Composable
fun UpdateSlicer(why: String? = null, onClose: (() -> Unit)? = null) {
    val ui = LocalPlatform.current
    val scope = rememberCoroutineScope()
    var progress by remember { mutableStateOf<Float?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val next = StudioSession.pluginUpdate
    // Kept for the session, so leaving Studio while Android installs it doesn't lose it.
    val target = StudioSession.pluginInstalling
    val handed = target != null
    // Android replaces the plugin in place: once its version reaches the one handed over, the offer goes. Looked at for
    // a few minutes only (the installer may have been cancelled); Studio looks again whenever it opens.
    // Each handoff watches afresh ([StudioSession.pluginAttempt]), also when the same release is tried again.
    if (target != null) LaunchedEffect(target, StudioSession.pluginAttempt) {
        repeat(INSTALL_WATCH_SECONDS) {
            if (reconcilePluginUpdate(ui)) return@LaunchedEffect
            kotlinx.coroutines.delay(1000)
        }
    }
    Card {
        Row(verticalAlignment = Alignment.CenterVertically) {
            T("Update the slicer", 16.sp, weight = FontWeight.Bold, modifier = Modifier.weight(1f))
            if (onClose != null) T("Not now", 14.sp, C.Sub, modifier = Modifier.clickable(onClick = onClose).padding(4.dp))
        }
        why?.let { Gap(4.dp); T(it, 14.sp, C.Red, lh = 20.sp) }
        Gap(4.dp)
        T(pluginVersions(ui.slicerPluginVersion(), next?.version) + " " + UPDATE_CHECKS, 14.sp, C.Sub, lh = 20.sp)
        Gap(12.dp)
        if (busy) {
            val p = progress
            if (p == null) LinearProgressIndicator(Modifier.fillMaxWidth(), color = C.Accent, trackColor = C.Track)
            else LinearProgressIndicator({ p }, Modifier.fillMaxWidth(), color = C.Accent, trackColor = C.Track)
            Gap(8.dp)
            T(if (p == null) "Checking…" else "Downloading… ${(p * 100).toInt()}%", 13.sp, C.Sub)
        } else AccentButton(if (handed) "Update again" else "Update slicer") {
            busy = true; error = null; progress = null
            scope.launch {
                try {
                    // Already installed meanwhile: nothing to do. Nothing newer published: don't download it again.
                    if (reconcilePluginUpdate(ui)) return@launch
                    val latest = ui.latestSlicerPlugin()
                    // Read after the release: Android may have installed it meanwhile.
                    if (reconcilePluginUpdate(ui)) return@launch
                    val have = ui.slicerPluginVersion()
                    if (have != null && !pluginUpdateAvailable(have, latest.version)) {
                        // Said where it outlives this card: the stale offer (and with it the card) goes.
                        error = NO_NEWER_SLICER; StudioSession.notice = NO_NEWER_SLICER; StudioSession.pluginUpdate = null
                    }
                    else {
                        if (StudioSession.notice == NO_NEWER_SLICER) StudioSession.notice = null // a newer one replaces it
                        StudioSession.pluginUpdate = latest
                        ui.updateSlicerPlugin(latest) { progress = it } // the release just checked, not a new read
                        StudioSession.pluginInstalling = latest.version; StudioSession.pluginAttempt++
                    }
                }
                catch (e: CancellationException) { throw e }
                catch (e: Throwable) { error = failureText(e) }
                finally { busy = false }
            }
        }
        if (handed && !busy) { Gap(8.dp); T("Confirm the update when Android asks, then slice again.", 13.sp, C.Sub, lh = 18.sp) }
        error?.let { Gap(8.dp); T(it, 13.sp, C.Red, lh = 18.sp) }
    }
}

/** Shown before anything is downloaded: the add-on comes from GitHub, outside any app store's checks. */
const val SLICER_CONSENT = "The add-on is downloaded from GitHub, not from your app store, so the store's own checks " +
    "do not apply to it. Pandy checks its checksum and that it is signed with Pandy's key before it is installed. " +
    "Nothing is downloaded unless you tap Download and install; Pandy works without it."

/** Shown on the Studio tab until the slicer plugin is installed. */
@Composable
fun GetSlicer() {
    val ui = LocalPlatform.current
    val scope = rememberCoroutineScope()
    var progress by remember { mutableStateOf<Float?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var handed by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().background(C.Bg).verticalScroll(rememberScrollState()).statusBarsPadding().padding(horizontal = 16.dp)) {
        Gap(20.dp)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Logo(Modifier.size(44.dp))
            Spacer(Modifier.width(12.dp))
            Column {
                T("Studio", 26.sp, weight = FontWeight.Bold)
                T("Slice your own models on this phone", 14.sp, C.Sub)
            }
        }
        Gap(24.dp)
        Card {
            T("Get the slicer", 18.sp, weight = FontWeight.Bold)
            Gap(6.dp)
            T("Studio opens your STL and 3MF files, lets you arrange them and choose the print settings, then slices and " +
                "prints them on your printer, without a computer.", 14.sp, C.Sub, lh = 20.sp)
            Gap(10.dp)
            T("Slicing is done by Bambu Studio's or OrcaSlicer's own engine, which Pandy installs as a separate add-on (about 180 MB). " +
                "It is free software under the AGPL licence, published with its source; Pandy itself stays MIT.", 14.sp, C.Sub, lh = 20.sp)
            Gap(10.dp)
            T(SLICER_CONSENT, 14.sp, C.Sub, lh = 20.sp)
            Gap(16.dp)
            if (busy) {
                val p = progress
                if (p == null) LinearProgressIndicator(Modifier.fillMaxWidth(), color = C.Accent, trackColor = C.Track)
                else LinearProgressIndicator({ p }, Modifier.fillMaxWidth(), color = C.Accent, trackColor = C.Track)
                Gap(8.dp)
                T(if (p == null) "Checking…" else "Downloading… ${(p * 100).toInt()}%", 13.sp, C.Sub)
            } else AccentButton(if (handed) "Install again" else "Download and install") {
                busy = true; error = null; progress = null
                scope.launch {
                    try { ui.installSlicerPlugin { progress = it }; handed = true }
                    catch (e: CancellationException) { throw e }
                    catch (e: Throwable) { error = failureText(e) }
                    finally { busy = false }
                }
            }
            if (handed && !busy) { Gap(8.dp); T("Confirm the installation when Android asks. Studio opens here as soon as it is done.", 13.sp, C.Sub, lh = 18.sp) }
            error?.let { Gap(8.dp); T(it, 13.sp, C.Red, lh = 18.sp) }
        }
        Gap(12.dp)
        SetupNote("How Pandy slices on the phone, and how the slicer is tested against Bambu Studio.", "docs/studio.md")
        Gap(28.dp)
    }
}

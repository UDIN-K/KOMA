package eu.kanade.tachiyomi.extension.api

import android.content.Context
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.extension.model.Extension
import eu.kanade.tachiyomi.extension.model.LoadResult
import eu.kanade.tachiyomi.extension.util.ExtensionLoader
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.awaitSuccess
import exh.source.BlacklistedSources
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.protobuf.ProtoBuf
import okio.Buffer
import okio.GzipSource
import okio.buffer
import logcat.LogPriority
import mihon.domain.extensionrepo.interactor.GetExtensionRepo
import mihon.domain.extensionrepo.interactor.UpdateExtensionRepo
import mihon.domain.extensionrepo.model.ExtensionRepo
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import uy.kohesive.injekt.injectLazy
import java.time.Instant
import kotlin.time.Duration.Companion.days

internal class ExtensionApi {

    private val networkService: NetworkHelper by injectLazy()
    private val preferenceStore: PreferenceStore by injectLazy()
    private val getExtensionRepo: GetExtensionRepo by injectLazy()
    private val updateExtensionRepo: UpdateExtensionRepo by injectLazy()
    private val extensionManager: ExtensionManager by injectLazy()

    // SY -->
    private val sourcePreferences: SourcePreferences by injectLazy()

    // SY <--
    private val json: Json by injectLazy()

    private val lastExtCheck: Preference<Long> by lazy {
        preferenceStore.getLong(Preference.appStateKey("last_ext_check"), 0)
    }

    suspend fun findExtensions(): List<Extension.Available> {
        return withIOContext {
            getExtensionRepo.getAll()
                .map { async { getExtensions(it) } }
                .awaitAll()
                .flatten()
        }
    }

    private suspend fun getExtensions(extRepo: ExtensionRepo): List<Extension.Available> {
        val repoBaseUrl = extRepo.baseUrl
        return try {
            fetchExtensions(repoBaseUrl)
        } catch (e: Throwable) {
            logcat(LogPriority.ERROR, e) { "Failed to get extensions from $repoBaseUrl" }
            emptyList()
        }
    }

    /**
     * Resolves the effective index for a repo:
     * - repo.json may point at a v2 index via `index_v2` (protobuf stores)
     * - otherwise prefer `index.pb`, falling back to the legacy `index.min.json` array
     */
    private suspend fun fetchExtensions(repoBaseUrl: String): List<Extension.Available> {
        val indexUrl = repoIndexV2Url(repoBaseUrl)
            ?: if (indexExists(repoFileUrl(repoBaseUrl, "index.pb"))) {
                repoFileUrl(repoBaseUrl, "index.pb")
            } else {
                repoFileUrl(repoBaseUrl, "index.min.json")
            }
        return fetchFromIndexUrl(indexUrl, repoBaseUrl)
    }

    /** Join a repo base URL with a file name, tolerating a trailing slash on the base. */
    private fun repoFileUrl(repoBaseUrl: String, name: String): String {
        return "${repoBaseUrl.trimEnd('/')}/$name"
    }

    private suspend fun fetchFromIndexUrl(
        indexUrl: String,
        repoBaseUrl: String,
    ): List<Extension.Available> {
        val bytes = fetchIndexBytes(indexUrl)
        return when (bytes.firstOrNull()) {
            // "[" -> legacy JSON array. Keiyoushi keeps only a stub here, so try
            // rewriting to repo.json first (upstream ExtensionStoreService behaviour)
            0x5B.toByte() -> {
                val mapped = fetchFromRepoJson(repoBaseUrl)
                if (mapped != null) {
                    mapped
                } else {
                    with(json) {
                        decodeFromString<List<ExtensionJsonObject>>(bytes.decodeToString())
                    }.toExtensions(repoBaseUrl)
                }
            }
            // "{" -> JSON object: legacy repo pointer or protobuf store served as JSON
            0x7B.toByte() -> {
                val indexV2 = (json.parseToJsonElement(bytes.decodeToString()) as? JsonObject)
                    ?.get("index_v2")
                    ?.let { if (it is JsonPrimitive) it.content else null }
                if (indexV2 != null) {
                    fetchFromIndexUrl(indexV2, repoBaseUrl)
                } else {
                    json.decodeFromString<ExtensionStoreIndex>(bytes.decodeToString())
                        .toAvailableExtensions(repoBaseUrl)
                }
            }
            // anything else -> protobuf (handles gzipped index.pb too)
            else -> ProtoBuf.decodeFromByteArray(ExtensionStoreIndex.serializer(), bytes)
                .toAvailableExtensions(repoBaseUrl)
        }
    }

    private suspend fun repoIndexV2Url(repoBaseUrl: String): String? {
        return try {
            val response = networkService.client
                .newCall(GET(repoFileUrl(repoBaseUrl, "repo.json")))
                .awaitSuccess()
            response.body.source().use { source ->
                source.readUtf8()
            }.let { text ->
                (json.parseToJsonElement(text) as? JsonObject)
                    ?.get("index_v2")
                    ?.let { if (it is JsonPrimitive) it.content else null }
            }
        } catch (e: Throwable) {
            logcat(LogPriority.WARN) { "No index_v2 for $repoBaseUrl" }
            null
        }
    }

    private suspend fun fetchFromRepoJson(repoBaseUrl: String): List<Extension.Available>? {
        val indexV2 = repoIndexV2Url(repoBaseUrl) ?: return null
        return try {
            fetchFromIndexUrl(indexV2, repoBaseUrl)
        } catch (e: Throwable) {
            null
        }
    }

    private suspend fun indexExists(url: String): Boolean {
        return try {
            networkService.client.newCall(GET(url)).awaitSuccess().use { true }
        } catch (e: Throwable) {
            false
        }
    }

    private suspend fun fetchIndexBytes(url: String): ByteArray {
        val response = networkService.client.newCall(GET(url)).awaitSuccess()
        val raw = response.body.source().readByteArray()
        // gzip magic 0x1f 0x8b
        return if (raw.size >= 2 && raw[0] == 0x1f.toByte() && raw[1] == 0x8b.toByte()) {
            GzipSource(Buffer().write(raw)).buffer().readByteArray()
        } else {
            raw
        }
    }

    suspend fun checkForUpdates(
        context: Context,
        fromAvailableExtensionList: Boolean = false,
    ): List<Extension.Installed>? {
        // Limit checks to once a day at most
        if (!fromAvailableExtensionList &&
            Instant.now().toEpochMilli() < lastExtCheck.get() + 1.days.inWholeMilliseconds
        ) {
            return null
        }

        // Update extension repo details
        updateExtensionRepo.awaitAll()

        val extensions = if (fromAvailableExtensionList) {
            extensionManager.availableExtensionsFlow.value
        } else {
            findExtensions().also { lastExtCheck.set(Instant.now().toEpochMilli()) }
        }

        // SY -->
        val blacklistEnabled = sourcePreferences.enableSourceBlacklist.get()
        // SY <--

        val installedExtensions = ExtensionLoader.loadExtensions(context)
            .filterIsInstance<LoadResult.Success>()
            .map { it.extension }
            // SY -->
            .filterNot { it.isBlacklisted(blacklistEnabled) }
        // SY <--

        val extensionsWithUpdate = mutableListOf<Extension.Installed>()
        for (installedExt in installedExtensions) {
            val pkgName = installedExt.pkgName
            val availableExt = extensions.find { it.pkgName == pkgName } ?: continue
            val hasUpdatedVer = availableExt.versionCode > installedExt.versionCode
            val hasUpdatedLib = availableExt.libVersion > installedExt.libVersion
            val hasUpdate = hasUpdatedVer || hasUpdatedLib
            if (hasUpdate) {
                extensionsWithUpdate.add(installedExt)
            }
        }

        if (extensionsWithUpdate.isNotEmpty()) {
            ExtensionUpdateNotifier(context).promptUpdates(extensionsWithUpdate.map { it.name })
        }

        return extensionsWithUpdate
    }

    private fun List<ExtensionJsonObject>.toExtensions(repoUrl: String): List<Extension.Available> {
        return this
            .filter {
                val libVersion = it.extractLibVersion()
                libVersion in ExtensionLoader.SUPPORTED_LIB_VERSIONS
            }
            .map {
                Extension.Available(
                    name = it.name.substringAfter("Tachiyomi: "),
                    pkgName = it.pkg,
                    versionName = it.version,
                    versionCode = it.code,
                    libVersion = it.extractLibVersion(),
                    lang = it.lang,
                    isNsfw = it.nsfw == 1,
                    sources = it.sources?.map(extensionSourceMapper).orEmpty(),
                    apkName = it.apk,
                    iconUrl = "$repoUrl/icon/${it.pkg}.png",
                    repoUrl = repoUrl,
                )
            }
    }

    fun getApkUrl(extension: Extension.Available): String {
        return if (extension.apkName.startsWith("http")) {
            extension.apkName
        } else {
            "${extension.repoUrl}/apk/${extension.apkName}"
        }
    }

    private fun ExtensionJsonObject.extractLibVersion(): Double {
        return version.substringBeforeLast('.').toDouble()
    }

    // SY -->
    private fun Extension.isBlacklisted(
        blacklistEnabled: Boolean = sourcePreferences.enableSourceBlacklist.get(),
    ): Boolean {
        return pkgName in BlacklistedSources.BLACKLISTED_EXTENSIONS && blacklistEnabled
    }
    // SY <--
}

@Serializable
private data class ExtensionJsonObject(
    val name: String,
    val pkg: String,
    val apk: String,
    val lang: String,
    val code: Long,
    val version: String,
    val nsfw: Int,
    val sources: List<ExtensionSourceJsonObject>?,
)

@Serializable
private data class ExtensionSourceJsonObject(
    val id: Long,
    val lang: String,
    val name: String,
    val baseUrl: String,
)

private val extensionSourceMapper: (ExtensionSourceJsonObject) -> Extension.Available.Source = {
    Extension.Available.Source(
        id = it.id,
        lang = it.lang,
        name = it.name,
        baseUrl = it.baseUrl,
    )
}

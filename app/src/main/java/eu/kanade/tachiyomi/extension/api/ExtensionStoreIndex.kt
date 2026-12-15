package eu.kanade.tachiyomi.extension.api

import eu.kanade.tachiyomi.extension.model.Extension
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNames
import kotlinx.serialization.protobuf.ProtoNumber

/**
 * Protobuf store index, as served at `index.pb` by repos that moved away from
 * the legacy `index.min.json` array (e.g. keiyoushi).
 * Schema mirrors mihon's NetworkExtensionStore so JSON variants decode too.
 */
@Serializable
data class ExtensionStoreIndex(
    @ProtoNumber(1) val name: String,
    @ProtoNumber(2) val badgeLabel: String = "",
    @ProtoNumber(3) val signingKey: String = "",
    @ProtoNumber(4) val contact: Contact = Contact(""),
    @ProtoNumber(5) val iconUrl: String? = null,
    @ProtoNumber(101) val extensionList: ExtensionList? = null,
    @ProtoNumber(102) val extensionListUrl: String? = null,
) {
    @Serializable
    data class Contact(
        @ProtoNumber(1) val website: String,
        @ProtoNumber(2) val discord: String? = null,
    )

    @Serializable
    data class ExtensionList(@ProtoNumber(1) val extensions: List<Extension>)

    @Serializable
    data class Extension(
        @ProtoNumber(1) val name: String,
        @ProtoNumber(2) val packageName: String,
        @ProtoNumber(3) val resources: Resources,
        @ProtoNumber(4) val extensionLib: String,
        @ProtoNumber(5) val versionCode: Long,
        @ProtoNumber(6) val versionName: String,
        @ProtoNumber(7) val contentWarning: ContentWarning = ContentWarning.SAFE,
        @ProtoNumber(8) val sources: List<Source> = emptyList(),
    )

    @Serializable
    data class Resources(
        @ProtoNumber(1) val apkUrl: String,
        @ProtoNumber(2) val iconUrl: String,
    )

    @Serializable
    data class Source(
        @ProtoNumber(1) val id: Long,
        @ProtoNumber(2) val name: String,
        @ProtoNumber(3) val language: String,
        @ProtoNumber(4) val homeUrl: String = "",
    )

    enum class ContentWarning {
        @JsonNames("CONTENT_WARNING_UNSPECIFIED")
        @ProtoNumber(0)
        UNSPECIFIED,

        @JsonNames("CONTENT_WARNING_SAFE")
        @ProtoNumber(1)
        SAFE,

        @JsonNames("CONTENT_WARNING_MIXED")
        @ProtoNumber(2)
        MIXED,

        @JsonNames("CONTENT_WARNING_NSFW")
        @ProtoNumber(3)
        NSFW,
    }
}

internal fun ExtensionStoreIndex.toAvailableExtensions(repoUrl: String): List<Extension.Available> {
    return extensionList?.extensions?.mapNotNull { extension ->
        val libVersion = extension.extensionLib.toDoubleOrNull() ?: return@mapNotNull null
        val langs = extension.sources.map { it.language }.toSet()
        Extension.Available(
            name = extension.name,
            pkgName = extension.packageName,
            versionName = extension.versionName,
            versionCode = extension.versionCode,
            libVersion = libVersion,
            lang = if (langs.size == 1) langs.first() else "all",
            isNsfw = extension.contentWarning != ExtensionStoreIndex.ContentWarning.SAFE,
            sources = extension.sources.map { source ->
                Extension.Available.Source(
                    id = source.id,
                    lang = source.language,
                    name = source.name,
                    baseUrl = source.homeUrl,
                )
            },
            apkName = extension.resources.apkUrl,
            iconUrl = extension.resources.iconUrl,
            repoUrl = repoUrl,
        )
    }.orEmpty()
}
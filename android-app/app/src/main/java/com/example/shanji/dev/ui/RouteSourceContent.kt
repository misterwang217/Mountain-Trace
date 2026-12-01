package com.example.shanji.dev.ui

/** Describes saved provenance metadata, not a fresh file or remote-status verification. */
internal fun routeSourceContentLabel(
    routeId: String?, versionId: String?, sourceHash: String?, contentHash: String?,
): String? {
    if (routeId == null && versionId == null && sourceHash == null) return null
    val digest = Regex("[0-9a-f]{64}")
    if (routeId.isNullOrBlank() || versionId.isNullOrBlank() ||
        sourceHash == null || !digest.matches(sourceHash) || contentHash == null || !digest.matches(contentHash))
        return "来源信息不完整，内容与来源版本的关系未知。"
    return if (sourceHash == contentHash) "此副本内容与来源版本一致（按已保存摘要比对）。"
    else "此副本内容已在本地修改；来源仅用于追溯原版本（按已保存摘要比对）。"
}

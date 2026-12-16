package com.motionsalt.colabhost

import android.content.Intent
import android.webkit.MimeTypeMap
import java.util.Locale

internal fun colabDocumentIntent(accept: Array<String>?, multiple: Boolean): Intent {
    val types = accept.orEmpty().flatMap { it.split(',') }.mapNotNull { value ->
        val type = value.trim().lowercase(Locale.ROOT)
        when {
            type.startsWith('.') -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(type.drop(1))
            type.matches(Regex("(?:[a-z0-9.+_-]+|\\*)/(?:[a-z0-9.+_-]+|\\*)")) -> type
            else -> null
        }
    }.distinct()
    return Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        type = types.singleOrNull() ?: "*/*"
        if (types.size > 1 && "*/*" !in types) putExtra(Intent.EXTRA_MIME_TYPES, types.toTypedArray())
        if (multiple) putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}

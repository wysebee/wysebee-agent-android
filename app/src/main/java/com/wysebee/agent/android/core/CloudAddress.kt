package com.wysebee.agent.android.core

import java.net.URI

/** A Wysebee Cloud's address (this build's, `DEFAULT_CLOUD_URL`, or the one a link keeps). */
object CloudAddress {
    /** The host of an address, for saying it. */
    fun host(url: String): String = runCatching { URI(url).host }.getOrNull() ?: url
}

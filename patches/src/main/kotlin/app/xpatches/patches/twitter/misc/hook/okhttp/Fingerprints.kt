/*
 * Ported from ReVanced Patches (GPLv3) - https://github.com/ReVanced/revanced-patches
 * Part of X Patches - https://github.com/Internetservice/x-patches
 */

package app.xpatches.patches.twitter.misc.hook.okhttp

import app.morphe.patcher.Fingerprint

internal object OkHttpClientBuilderBuildFingerprint : Fingerprint(
    definingClass = "Lokhttp3/OkHttpClient\$Builder;",
    name = "build",
)

/**
 * The stream that decodes Brotli. X has the decoder under other names than its makers gave it,
 * which leaves what it says when it fails to tell it by.
 */
internal object BrotliInputStreamFingerprint : Fingerprint(
    name = "<init>",
    parameters = listOf("Ljava/io/InputStream;"),
    strings = listOf("Brotli decoder initialization failed"),
    custom = { _, classDef -> classDef.superclass == "Ljava/io/InputStream;" },
)

internal object BrotliClassNameFingerprint : Fingerprint(
    definingClass = "Lapp/xpatches/extension/twitter/patches/hook/okhttp/CustomNetworkInterceptorPatch;",
    name = "brotliClassName",
    returnType = "Ljava/lang/String;",
    parameters = listOf(),
)

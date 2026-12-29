package dev.finalish.core.network

import okhttp3.OkHttpClient

internal fun OkHttpClient.Builder.addDebugLogging(): OkHttpClient.Builder = this

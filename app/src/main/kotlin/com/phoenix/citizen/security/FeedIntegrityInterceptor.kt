package com.phoenix.citizen.security

import okhttp3.Interceptor
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

/**
 * Reads the exact bytes of /api/detections, checks the PHOENIX signature, records the verdict
 * and hands the same bytes on unchanged. It never drops or alters the response.
 */
class FeedIntegrityInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val resp = chain.proceed(chain.request())
        if (!chain.request().url.encodedPath.endsWith("/api/detections") || !resp.isSuccessful) return resp
        val body = resp.body ?: return resp
        val type = body.contentType()
        val bytes = body.bytes()
        FeedIntegrity.publish(FeedIntegrity.check(bytes, resp.header(FeedIntegrity.HEADER)))
        return resp.newBuilder().body(bytes.toResponseBody(type)).build()
    }
}

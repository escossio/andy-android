package io.github.escossio.andy.sdk.clientapi

import org.junit.Test

class AttentionRouterClientContextClientTest {
    @Test(expected = IllegalArgumentException::class)
    fun cleartextEndpointIsRejected() {
        AttentionRouterClientContextClient("http://example.invalid")
    }

    @Test(expected = IllegalArgumentException::class)
    fun missingEndpointIsRejected() {
        AttentionRouterClientContextClient("")
    }
}

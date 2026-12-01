package com.openlattice.chronicle

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.openlattice.chronicle.services.upload.CollectedUploadBody
import com.openlattice.chronicle.utils.Utils
import java.io.IOException
import okhttp3.Request
import org.junit.Assert.assertThrows
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class UploadClientHelloTest {
    @Test fun collectedUploadOffersHybridTls() {
        val args = InstrumentationRegistry.getArguments()
        val port = args.getString("tlsProbePort")?.toIntOrNull()
        assumeNotNull(port)
        val destination = "https://127.0.0.1:$port"
        val origin = if (args.getString("tlsProbeTrust") == "public") "https://example.invalid" else destination
        val factory = Utils.createRetrofitAdapter(origin).callFactory()
        val body = requireNotNull(CollectedUploadBody.encode(listOf("synthetic"), String::class.java))
        val request = Request.Builder().url("$destination/upload").post(body).build()
        // The capture listener stops during TLS, before it can receive the request.
        assertThrows(IOException::class.java) { factory.newCall(request).execute().use {} }
    }
}

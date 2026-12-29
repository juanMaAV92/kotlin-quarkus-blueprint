package com.juanmaav.blueprint.infra.client

import com.juanmaav.blueprint.infra.config.BodyCopy
import com.juanmaav.blueprint.infra.config.HttpExchangeLine
import com.juanmaav.blueprint.infra.config.HttpLogConfig
import com.juanmaav.blueprint.infra.config.HttpLogWriter
import com.juanmaav.blueprint.infra.config.MAX_PARSED_BODY_BYTES
import com.juanmaav.blueprint.infra.config.heldBytes
import com.juanmaav.platform.logger.threadLabel
import io.netty.buffer.ByteBufInputStream
import io.opentelemetry.context.Context
import jakarta.annotation.Priority
import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.Path
import jakarta.ws.rs.Priorities
import jakarta.ws.rs.client.ClientRequestContext
import jakarta.ws.rs.client.ClientRequestFilter
import jakarta.ws.rs.client.ClientResponseContext
import jakarta.ws.rs.client.ClientResponseFilter
import jakarta.ws.rs.ext.WriterInterceptor
import jakarta.ws.rs.ext.WriterInterceptorContext
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient
import org.jboss.resteasy.reactive.client.impl.ClientRequestContextImpl
import org.jboss.resteasy.reactive.client.impl.RestClientRequestContext
import java.io.ByteArrayInputStream
import java.io.FilterOutputStream
import java.io.OutputStream
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * One line per outgoing request, `http.client`, in the trace and with the thread of the caller.
 * Register it on every REST client; each has its switch, `app.http-log.clients.<configKey>.enabled`,
 * off by default. The line is written when the result of the call completes, not by the response
 * filter: a timeout or a refused connection never reaches that one. Each retry is a call.
 *
 * The bodies are only copied here, on whatever thread the client uses; [HttpLogWriter] parses them.
 */
@ApplicationScoped
// After NoHttpInTransactionFilter for the request; before the mapping of errors for the response.
@Priority(Priorities.USER + 100)
class HttpClientLogFilter(
    private val writer: HttpLogWriter,
    private val config: HttpLogConfig,
) : ClientRequestFilter,
    ClientResponseFilter,
    WriterInterceptor {
    /** The switch of each client, by its interface. */
    private val switches = ConcurrentHashMap<Class<*>, Boolean>()

    override fun filter(requestContext: ClientRequestContext) {
        runCatching {
            val call = (requestContext as ClientRequestContextImpl).restClientRequestContext
            // Without an exchange the rest of this filter does nothing: no copy and no line.
            val client = call.invokedMethod?.declaringClass ?: return
            if (!switches.computeIfAbsent(client, ::isLogged)) return
            // The request filters run on the caller, so both are its own.
            val exchange = Exchange(System.nanoTime(), Context.current(), threadLabel())
            requestContext.setProperty(EXCHANGE, exchange)
            call.result.whenComplete { _, failure ->
                runCatching { finish(requestContext, call, exchange, failure) }.onFailure(writer::lost)
            }
        }.onFailure(writer::lost)
    }

    private fun isLogged(client: Class<*>): Boolean {
        val key = client.getAnnotation(RegisterRestClient::class.java)?.configKey
        return config.clients()[key]?.enabled() == true
    }

    override fun aroundWriteTo(context: WriterInterceptorContext) {
        val exchange = context.getProperty(EXCHANGE) as? Exchange
        if (exchange == null || !config.errorBody() || context.mediaType?.subtype?.endsWith("json") != true) {
            context.proceed()
            return
        }
        val destination = context.outputStream
        val copy = BodyCopy()
        context.outputStream = CopyingOutputStream(destination, copy)
        try {
            context.proceed()
        } finally {
            context.outputStream = destination
        }
        exchange.request = Body(context.mediaType.toString(), copy.bytes(), copy.size)
    }

    override fun filter(
        requestContext: ClientRequestContext,
        responseContext: ClientResponseContext,
    ) {
        val exchange = requestContext.getProperty(EXCHANGE) as? Exchange ?: return
        if (!config.errorBody() || responseContext.status < BAD_REQUEST || !responseContext.hasEntity()) return
        runCatching {
            val type = responseContext.getHeaderString("content-type")
            // Already read whole by the client into memory, so it can be read and rewound. A streamed
            // one is left alone.
            val stream = responseContext.entityStream?.takeIf { it is ByteBufInputStream || it is ByteArrayInputStream }
            val size = (stream?.available() ?: responseContext.length).toLong().takeIf { it >= 0 }
            val bytes =
                stream?.takeIf { it.available() <= MAX_PARSED_BODY_BYTES }?.let {
                    it.mark(0)
                    try {
                        it.readAllBytes()
                    } finally {
                        it.reset()
                    }
                }
            exchange.response = Body(type, bytes, size)
        }.onFailure(writer::lost)
    }

    private fun finish(
        request: ClientRequestContext,
        call: RestClientRequestContext,
        exchange: Exchange,
        failure: Throwable?,
    ) {
        val duration = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - exchange.start)
        val status = call.responseStatus.takeIf { it > 0 }
        // An error status fails the call too, through the mapper of the client: the status says it all.
        val errorType =
            failure
                ?.takeIf { status == null || status < BAD_REQUEST }
                ?.let { generateSequence(it) { e -> e.cause.takeIf { cause -> cause !== e } }.last().javaClass.simpleName }
        val method = request.method
        val uri = request.uri
        val route = template(call.invokedMethod)
        val sent = call.httpClientRequest?.headers()
        val headers =
            sent?.map { it.key to it.value }
                ?: request.stringHeaders.flatMap { (name, values) -> values.map { name to it } }
        val failed = status != null && status >= BAD_REQUEST
        val requestBody = exchange.request.takeIf { failed }
        val responseBody = exchange.response.takeIf { failed }

        val held = heldBytes(uri.rawQuery, headers, requestBody?.bytes, responseBody?.bytes)

        writer.write("http.client", exchange.trace, exchange.thread, held) { sanitizer ->
            HttpExchangeLine(
                client = uri.host,
                method = method,
                route = route,
                status = status,
                durationMs = duration,
                query = sanitizer.query(uri.rawQuery),
                headers = sanitizer.headers(headers),
                errorType = errorType,
                requestBody = requestBody?.let { sanitizer.body(it.type, it.bytes, it.size) },
                responseBody = responseBody?.let { sanitizer.body(it.type, it.bytes, it.size) },
            )
        }
    }

    // From the annotations of the interface: the path of the URI carries the values.
    private fun template(method: Method?): String {
        if (method == null) return "unmatched"
        return listOfNotNull(
            method.declaringClass.getAnnotation(Path::class.java)?.value,
            method.getAnnotation(Path::class.java)?.value,
        ).map { it.trim('/') }.filter { it.isNotEmpty() }.joinToString("/", prefix = "/")
    }

    private class Body(
        val type: String?,
        val bytes: ByteArray?,
        val size: Long?,
    )

    /** What the client sends goes straight out; only a small part of it is held here. */
    private class CopyingOutputStream(
        destination: OutputStream,
        private val copy: BodyCopy,
    ) : FilterOutputStream(destination) {
        override fun write(b: Int) {
            out.write(b)
            copy.add(byteArrayOf(b.toByte()), 0, 1)
        }

        override fun write(
            b: ByteArray,
            off: Int,
            len: Int,
        ) {
            out.write(b, off, len)
            copy.add(b, off, len)
        }
    }

    private class Exchange(
        val start: Long,
        val trace: Context,
        val thread: String,
    ) {
        @Volatile
        var request: Body? = null

        @Volatile
        var response: Body? = null
    }

    private companion object {
        const val EXCHANGE = "app.http-log.exchange"
        const val BAD_REQUEST = 400
    }
}

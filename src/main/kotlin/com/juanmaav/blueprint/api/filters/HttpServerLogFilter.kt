package com.juanmaav.blueprint.api.filters

import com.juanmaav.blueprint.infra.config.BodyCopy
import com.juanmaav.blueprint.infra.config.HttpExchangeLine
import com.juanmaav.blueprint.infra.config.HttpLogConfig
import com.juanmaav.blueprint.infra.config.HttpLogWriter
import com.juanmaav.blueprint.infra.config.heldBytes
import com.juanmaav.platform.logger.threadLabel
import io.opentelemetry.context.Context
import io.quarkus.vertx.http.runtime.filters.Filters
import io.vertx.core.AsyncResult
import io.vertx.ext.web.RoutingContext
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.event.Observes
import jakarta.ws.rs.Path
import jakarta.ws.rs.container.ContainerRequestContext
import jakarta.ws.rs.container.ResourceInfo
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.resteasy.reactive.server.ServerRequestFilter
import java.io.FilterInputStream
import java.io.InputStream
import java.util.concurrent.TimeUnit

/**
 * One line per incoming request, `http.server`, written when it ends however it ends: a Vert.x
 * filter sees what never reaches a resource (unknown routes) and the end of every response.
 * What only JAX-RS knows, the route template and the body, [matched] leaves for it.
 */
@ApplicationScoped
class HttpServerLogFilter(
    private val writer: HttpLogWriter,
    private val config: HttpLogConfig,
    @param:ConfigProperty(name = "quarkus.smallrye-health.root-path", defaultValue = "/q/health")
    private val healthPath: String,
) {
    fun register(
        @Observes filters: Filters,
    ) {
        if (config.enabled()) filters.register(::observe, AFTER_SHUTDOWN_REFUSAL)
    }

    private fun observe(context: RoutingContext) {
        runCatching { track(context) }.onFailure(writer::lost)
        context.next()
    }

    private fun track(context: RoutingContext) {
        val path = context.normalizedPath()
        // A rerouted request goes through the filters again.
        if (path == healthPath || path.startsWith("$healthPath/") || context.get<Exchange>(EXCHANGE) != null) return
        val exchange = Exchange(System.nanoTime(), Context.current())
        context.put(EXCHANGE, exchange)
        context.addEndHandler { result -> runCatching { finish(context, exchange, result) }.onFailure(writer::lost) }
    }

    @ServerRequestFilter
    fun matched(
        request: ContainerRequestContext,
        resource: ResourceInfo,
        context: RoutingContext,
    ) {
        val exchange = context.get<Exchange>(EXCHANGE) ?: return
        runCatching {
            exchange.route = template(resource)
            if (config.errorBody() && request.hasEntity()) {
                val copy = CopyingInputStream(request.entityStream, request.mediaType?.subtype?.endsWith("json") == true)
                request.entityStream = copy
                exchange.body = copy
            }
        }.onFailure(writer::lost)
    }

    private fun template(resource: ResourceInfo): String =
        listOfNotNull(
            resource.resourceClass.getAnnotation(Path::class.java)?.value,
            resource.resourceMethod.getAnnotation(Path::class.java)?.value,
        ).map { it.trim('/') }.filter { it.isNotEmpty() }.joinToString("/", prefix = "/")

    // Runs inside the end of the response, with the connection locked: it only takes what the line
    // needs, which the writer builds and writes elsewhere.
    private fun finish(
        context: RoutingContext,
        exchange: Exchange,
        result: AsyncResult<Void>,
    ) {
        val duration = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - exchange.start)
        val request = context.request()
        val answered = result.succeeded() || context.response().ended()
        val status = if (answered) context.response().statusCode else null
        val errorType = if (answered) null else result.cause()?.javaClass?.simpleName ?: "ConnectionClosed"
        val method = request.method().name()
        val query = request.query()
        val headers = request.headers().map { it.key to it.value }
        val contentType = request.getHeader("content-type")
        val length = request.getHeader("content-length")?.toLongOrNull()
        // The thread that ended the response: that of the request, as a rule.
        val thread = threadLabel()
        val body = exchange.body?.copy?.takeIf { status != null && status >= BAD_REQUEST }
        val hasBody = body != null
        val copied = body?.bytes()
        val size = body?.let { length ?: it.size }
        val trace = exchange.trace
        val route = exchange.route

        // The line may wait: it must hold only these values, never the exchange or the body, which keep the request.
        writer.write("http.server", trace, thread, heldBytes(query, headers, copied)) { sanitizer ->
            HttpExchangeLine(
                method = method,
                route = route,
                status = status,
                durationMs = duration,
                query = sanitizer.query(query),
                headers = sanitizer.headers(headers),
                errorType = errorType,
                requestBody = if (hasBody) sanitizer.body(contentType, copied, size) else null,
            )
        }
    }

    private class Exchange(
        val start: Long,
        val trace: Context,
    ) {
        @Volatile
        var route = "unmatched"

        @Volatile
        var body: CopyingInputStream? = null
    }

    /** Copies what the application reads, if it is JSON. */
    private class CopyingInputStream(
        source: InputStream,
        keep: Boolean,
    ) : FilterInputStream(source) {
        val copy = BodyCopy(keep)

        override fun read(): Int = super.read().also { if (it >= 0) copy.add(byteArrayOf(it.toByte()), 0, 1) }

        override fun read(
            b: ByteArray,
            off: Int,
            len: Int,
        ): Int = super.read(b, off, len).also { if (it > 0) copy.add(b, off, it) }
    }

    private companion object {
        const val EXCHANGE = "app.http-log.exchange"
        const val BAD_REQUEST = 400

        /** Below that of ShutdownSequence: the requests it refuses get no line. */
        const val AFTER_SHUTDOWN_REFUSAL = 900
    }
}

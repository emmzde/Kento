package dev.kento.data.net

import dev.kento.core.text.tr
import dev.kento.llm.Adapter
import dev.kento.llm.ConnectionProxy
import okhttp3.Credentials
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketAddress
import javax.net.SocketFactory

/** Only connection-scoped settings: Android's default authenticator and global proxy are never mutated. */
fun OkHttpClient.forConnection(proxy: ConnectionProxy?): OkHttpClient {
    val builder = newBuilder().followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
    if (proxy == null) return builder.build()
    proxy.validate()
    if (proxy.type == "socks5") {
        // java.net.Proxy(Type.SOCKS, ...) uses a process-wide java.net.Authenticator. Isolate credentials and DNS.
        builder.proxy(Proxy.NO_PROXY)
        builder.socketFactory(SocksSockets(proxy))
        builder.dns(object : Dns {
            override fun lookup(hostname: String) = listOf(InetAddress.getByAddress(hostname, byteArrayOf(0, 0, 0, 0)))
        })
    } else {
        builder.proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(proxy.host, proxy.port)))
        if (proxy.username.isNotBlank()) builder.proxyAuthenticator { _, response ->
            if (response.code != 407 || response.request.header("Proxy-Authorization") != null ||
                response.header("Proxy-Authenticate") == "OkHttp-Preemptive") null
            else response.request.newBuilder().header("Proxy-Authorization",
                Credentials.basic(proxy.username, proxy.password)).build()
        }
    }
    return builder.build()
}

private class SocksSockets(private val proxy: ConnectionProxy) : SocketFactory() {
    override fun createSocket(): Socket = object : Socket(Proxy.NO_PROXY) {
        override fun connect(endpoint: SocketAddress, timeout: Int) {
            val destination = endpoint as InetSocketAddress
            val target = destination.hostString.toByteArray(Charsets.UTF_8)
            if (target.size !in 1..255) throw IOException("Invalid destination")
            val previous = soTimeout
            try {
                super.connect(InetSocketAddress(proxy.host, proxy.port), timeout)
                soTimeout = if (timeout == 0) 15_000 else timeout
                val src = DataInputStream(getInputStream())
                val dst = DataOutputStream(getOutputStream())
                val method = if (proxy.username.isNotEmpty()) 2 else 0
                dst.write(byteArrayOf(5, 1, method.toByte()))
                dst.flush()
                if (src.readUnsignedByte() != 5 || src.readUnsignedByte() != method) throw proxyAuth()
                if (method == 2) {
                    dst.writeByte(1)
                    for (value in listOf(proxy.username, proxy.password)) {
                        val bytes = value.toByteArray(Charsets.UTF_8)
                        dst.writeByte(bytes.size)
                        dst.write(bytes)
                    }
                    dst.flush()
                    if (src.readUnsignedByte() != 1 || src.readUnsignedByte() != 0) throw proxyAuth()
                }
                dst.write(byteArrayOf(5, 1, 0, 3))
                dst.writeByte(target.size)
                dst.write(target)
                dst.writeShort(destination.port)
                dst.flush()
                if (src.readUnsignedByte() != 5 || src.readUnsignedByte() != 0) throw IOException("SOCKS5 unavailable")
                src.readUnsignedByte()
                val size = when (src.readUnsignedByte()) {
                    1 -> 4
                    3 -> src.readUnsignedByte()
                    4 -> 16
                    else -> throw IOException("SOCKS5 address")
                }
                src.readFully(ByteArray(size + 2))
                soTimeout = previous
            } catch (error: IOException) {
                runCatching { close() }
                if (error is ProviderIssue) throw error
                throw ProviderIssue(tr("Прокси не отвечает"), code = "proxy")
            }
        }
    }
    override fun createSocket(host: String, port: Int) = createSocket().apply {
        connect(InetSocketAddress.createUnresolved(host, port))
    }
    override fun createSocket(host: InetAddress, port: Int) = createSocket(host.hostName, port)
    override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int) = createSocket().apply {
        bind(InetSocketAddress(local, localPort)); connect(InetSocketAddress.createUnresolved(host, port))
    }
    override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int) =
        createSocket(host.hostName, port, local, localPort)
}

internal fun proxyAuth() = ProviderIssue(tr("Прокси отклонил логин или пароль"), 407, code = "proxy_auth")

internal fun authenticated(url: HttpUrl, adapter: Adapter, key: String): Request.Builder {
    val p = adapter.profile
    var target = url
    val request = Request.Builder()
    if (adapter.protocol == "anthropic") request.header("anthropic-version", "2023-06-01")
    for ((name, value) in p.headers) request.header(name, value)
    val token = key.trim()
    if (token.isNotEmpty() && p.authHeader != "none") {
        if (p.authQuery.isNotBlank()) {
            require(target.isHttps || dev.kento.llm.localAddress(target.host))
            target = target.newBuilder().addQueryParameter(p.authQuery, token).build()
        } else {
            val header = p.authHeader.ifBlank {
                when {
                    p.engine in setOf("oneapi", "newapi", "litellm") -> "Authorization"
                    adapter.protocol == "anthropic" -> "x-api-key"
                    adapter.protocol == "gemini" -> "x-goog-api-key"
                    else -> "Authorization"
                }
            }
            val prefix = p.authPrefix ?: if (header.equals("Authorization", true)) "Bearer " else ""
            request.header(header, prefix + token)
        }
    }
    return request.url(target)
}

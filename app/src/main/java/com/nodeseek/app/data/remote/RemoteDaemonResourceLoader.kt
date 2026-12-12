package com.nodeseek.app.data.remote

import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap

/**
 * Loads and caches embedded cloud daemon Python scripts packaged under
 * `app/src/main/resources/daemons/<fileName>` via the JVM ClassLoader.
 *
 * Zero Android `Context` dependency: works identically in Android release/debug APKs
 * and pure JVM unit tests.
 */
object RemoteDaemonResourceLoader {

    private const val RESOURCE_PREFIX: String = "daemons/"
    private val cache = ConcurrentHashMap<String, String>()

    fun loadPythonScript(fileName: String): String {
        val cleanName = fileName.trim()
        require(cleanName.isNotEmpty() && !cleanName.contains('/') && !cleanName.contains("..")) {
            "Invalid daemon resource filename: $fileName"
        }
        return cache.computeIfAbsent(cleanName) { name ->
            val resourcePath = "$RESOURCE_PREFIX$name"
            val stream = openResourceStream(resourcePath)
                ?: error("Missing packaged cloud daemon resource: $resourcePath")
            stream.use { input ->
                input.readBytes().toString(StandardCharsets.UTF_8)
            }
        }
    }

    private fun openResourceStream(resourcePath: String): InputStream? {
        return RemoteDaemonResourceLoader::class.java.classLoader?.getResourceAsStream(resourcePath)
            ?: Thread.currentThread().contextClassLoader?.getResourceAsStream(resourcePath)
            ?: RemoteDaemonResourceLoader::class.java.getResourceAsStream("/$resourcePath")
    }
}

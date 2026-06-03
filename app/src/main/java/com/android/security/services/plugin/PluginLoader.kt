package com.android.security.services.plugin

import android.content.Context
import android.os.Build
import android.util.Log
import com.android.security.services.crypto.OpsCrypto
import dalvik.system.DexClassLoader
import dalvik.system.InMemoryDexClassLoader
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.jar.JarFile

class PluginLoader(private val context: Context) {

    data class PluginMeta(
        val id: String,
        val name: String,
        val version: String,
        val mainClass: String,
        val commands: List<String>,
        val description: String
    )

    data class LoadedPlugin(
        val meta: PluginMeta,
        val instance: Any,
        val classLoader: ClassLoader,
        val dexBytes: ByteArray
    )

    private val loadedPlugins = ConcurrentHashMap<String, LoadedPlugin>()
    private val pluginDir: File = File(context.filesDir, "plugins")
    private val useInMemory = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O

    init {
        pluginDir.mkdirs()
    }

    fun loadPlugin(dexBytes: ByteArray, signature: String? = null): String? {
        return try {
            val pluginId = "plugin_${System.currentTimeMillis().toString(36)}"

            // Verify signature if provided
            if (signature != null) {
                val computed = md5(dexBytes)
                if (computed != signature) {
                    return "Signature mismatch: expected $signature, got $computed"
                }
            }

            val classLoader: ClassLoader
            if (useInMemory) {
                // InMemoryDexClassLoader — no disk writes (API 26+)
                val buffer = ByteBuffer.wrap(dexBytes)
                classLoader = InMemoryDexClassLoader(buffer, context.classLoader)
            } else {
                // Fallback for pre-26 (write to disk)
                val dexFile = File(pluginDir, "$pluginId.dex")
                dexFile.writeBytes(dexBytes)
                val optimizedDir = File(pluginDir, "optimized")
                optimizedDir.mkdirs()
                classLoader = DexClassLoader(
                    dexFile.absolutePath,
                    optimizedDir.absolutePath,
                    null,
                    context.classLoader
                )
            }

            // Read plugin manifest from DEX
            val meta = readPluginMetaInMemory(dexBytes, classLoader) ?: run {
                return "Missing or invalid plugin manifest"
            }

            // Instantiate main class
            val clazz = classLoader.loadClass(meta.mainClass)
            val instance = clazz.getDeclaredConstructor().newInstance()

            val plugin = LoadedPlugin(meta, instance, classLoader, dexBytes)
            loadedPlugins[meta.id] = plugin

            "${meta.name} v${meta.version} (${meta.commands.size} commands) loaded via " +
                    (if (useInMemory) "InMemoryDexClassLoader" else "DexClassLoader")
        } catch (e: Exception) {
            "Plugin load failed: ${e.message?.take(80) ?: "unknown"}"
        }
    }

    fun loadPluginFromFile(file: File): String? {
        return try {
            val bytes = file.readBytes()
            loadPlugin(bytes)
        } catch (e: Exception) {
            "Failed to load ${file.name}: ${e.message?.take(50)}"
        }
    }

    fun unloadPlugin(id: String): Boolean {
        val plugin = loadedPlugins.remove(id) ?: return false
        try {
            // Remove any on-disk cache if fallback was used
            val dexFile = File(pluginDir, "$id.dex")
            if (dexFile.exists()) dexFile.delete()
            val cached = File(pluginDir, "optimized")
            if (cached.exists()) {
                cached.listFiles()?.forEach {
                    if (it.name.startsWith(id)) it.delete()
                }
            }
        } catch (_: Exception) {}
        return true
    }

    fun getPlugin(id: String): LoadedPlugin? = loadedPlugins[id]

    fun getPluginForCommand(cmd: String): LoadedPlugin? {
        for (plugin in loadedPlugins.values) {
            if (plugin.meta.commands.any { it.equals(cmd, ignoreCase = true) }) {
                return plugin
            }
        }
        return null
    }

    fun executeCommand(cmd: String, payload: String?): String? {
        val plugin = getPluginForCommand(cmd) ?: return null
        return try {
            val method = plugin.instance.javaClass.getMethod("handleCommand", String::class.java, String::class.java)
            method.invoke(plugin.instance, cmd, payload) as? String
        } catch (e: Exception) {
            "Plugin error: ${e.message?.take(80) ?: "unknown"}"
        }
    }

    fun getLoadedPlugins(): List<PluginMeta> = loadedPlugins.values.map { it.meta }

    fun getPluginDir(): File = pluginDir

    fun loadAllSaved(): List<String> {
        val results = mutableListOf<String>()
        // Only load from disk if we have saved DEX files (pre-API26 fallback)
        if (!useInMemory) {
            val dexFiles = pluginDir.listFiles { f -> f.extension == "dex" } ?: return results
            for (dexFile in dexFiles) {
                try {
                    val bytes = dexFile.readBytes()
                    val result = loadPlugin(bytes)
                    results.add(result ?: "Loaded ${dexFile.name}")
                } catch (e: Exception) {
                    results.add("Failed ${dexFile.name}: ${e.message}")
                }
            }
        }
        return results
    }

    fun getStatusReport(): String {
        if (loadedPlugins.isEmpty()) return "No dynamic plugins loaded"
        return loadedPlugins.values.joinToString("\n") { p ->
            "  + ${p.meta.name} v${p.meta.version} [${p.meta.commands.joinToString(",")}]"
        }
    }

    private fun readPluginMetaInMemory(dexBytes: ByteArray, classLoader: ClassLoader): PluginMeta? {
        return try {
            // Write to temp for JarFile reading (JarFile needs a file)
            val tempDir = File(pluginDir, "tmp")
            tempDir.mkdirs()
            val tempFile = File(tempDir, "meta_${System.nanoTime()}.dex")
            tempFile.writeBytes(dexBytes)
            val meta = readPluginMeta(tempFile)
            tempFile.delete()
            meta
        } catch (_: Exception) { null }
    }

    private fun readPluginMeta(dexFile: File): PluginMeta? {
        return try {
            val jar = JarFile(dexFile)
            val entry = jar.getJarEntry("plugin.json") ?: jar.getJarEntry("META-INF/plugin.json") ?: run {
                jar.close(); return null
            }
            val json = jar.getJarEntry("plugin.json")?.let { jar.getInputStream(it).bufferedReader().readText() }
                ?: jar.getJarEntry("META-INF/plugin.json")?.let { jar.getInputStream(it).bufferedReader().readText() }
            jar.close()
            if (json == null) return null
            val obj = org.json.JSONObject(json)
            PluginMeta(
                id = obj.getString("id"),
                name = obj.getString("name"),
                version = obj.getString("version"),
                mainClass = obj.getString("main"),
                commands = obj.optJSONArray("commands")?.let { arr ->
                    (0 until arr.length()).map { arr.getString(it) }
                } ?: emptyList(),
                description = obj.optString("description", "")
            )
        } catch (_: Exception) { null }
    }

    private fun md5(bytes: ByteArray): String = try {
        val md = java.security.MessageDigest.getInstance("MD5")
        val digest = md.digest(bytes)
        digest.joinToString("") { "%02x".format(it) }
    } catch (_: Exception) { "" }
}
